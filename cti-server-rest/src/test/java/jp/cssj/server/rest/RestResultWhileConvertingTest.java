package jp.cssj.server.rest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import javax.servlet.ReadListener;
import javax.servlet.ServletInputStream;
import javax.servlet.ServletOutputStream;
import javax.servlet.WriteListener;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import jp.cssj.cti2.CTISession;
import jp.cssj.cti2.message.MessageHandler;
import jp.cssj.cti2.progress.ProgressListener;
import jp.cssj.cti2.results.Results;
import jp.cssj.server.ConversionGate;
import net.zamasoft.zstream.io.FragmentedOutput;
import net.zamasoft.zstream.resolver.Source;
import net.zamasoft.zstream.resolver.SourceMetadata;
import net.zamasoft.zstream.resolver.SourceResolver;
import net.zamasoft.zstream.resolver.util.SimpleSourceMetadata;

/**
 * Results already closed can be read by path while the conversion is still adding results (2026-11-06).
 *
 * <p>
 * cti.li streams the pages of a book and fetches each page's fonts as soon as the page arrives. One font of a page
 * came back 404 while its neighbours, closed just before and after it, came back 200: the path form looked the result
 * up in the session's HashMap without the lock under which the conversion thread adds to it, and a lookup during a
 * resize of the map missed a result that was there (17 of 871,083 reads of 20,000 results before the fix).
 * </p>
 */
class RestResultWhileConvertingTest {
	private static final int READERS = 4;

	@Test
	void closedResultsAreFoundWhileTheConversionAddsMore() throws Exception {
		final StreamingEngine engine = new StreamingEngine(8_000);
		final RestSession session = new RestSession(engine, true, false, 60000L, ConversionGate.UNLIMITED);
		try {
			assertTrue(session.transcode(request("X", Map.of("rest.async", "true")), new MockResponse().response));
			final HttpServletRequest get = request("", Map.of());
			final List<String> missed = Collections.synchronizedList(new ArrayList<>());
			final AtomicInteger reads = new AtomicInteger();
			final List<Thread> readers = new ArrayList<>();
			for (int r = 0; r < READERS; ++r) {
				readers.add(Thread.ofPlatform().start(() -> {
					try {
						while (!engine.finished) {
							final int closed = engine.closed.get();
							if (closed == 0) {
								Thread.onSpinWait();
								continue;
							}
							final String uri = uri(ThreadLocalRandom.current().nextInt(closed));
							final MockResponse res = new MockResponse();
							session.resultByPath(get, res.response, uri);
							reads.incrementAndGet();
							if (res.status != 200) {
								missed.add(uri + " " + res.status);
							}
						}
					} catch (final Exception e) {
						missed.add(e.toString());
					}
				}));
			}
			assertTrue(engine.done.await(120, TimeUnit.SECONDS), "変換が終わらない");
			for (final Thread reader : readers) {
				reader.join();
			}
			assertTrue(reads.get() > 0, "結果を一度も読んでいない");
			assertEquals(List.of(), missed.subList(0, Math.min(10, missed.size())),
					missed.size() + " of " + reads.get() + " reads of closed results failed");
		} finally {
			session.close();
		}
	}

	/** The lookup waits for the lock under which the conversion adds results, instead of reading the maps beside it. */
	@Test
	void aResultIsLookedUpUnderTheSessionLock() throws Exception {
		final StreamingEngine engine = new StreamingEngine(1);
		final RestSession session = new RestSession(engine, true, false, 60000L, ConversionGate.UNLIMITED);
		try {
			assertTrue(session.transcode(request("X", Map.of("rest.async", "true")), new MockResponse().response));
			assertTrue(engine.done.await(10, TimeUnit.SECONDS), "変換が終わらない");
			final HttpServletRequest get = request("", Map.of());
			// Load the classes of the path first, so that the only monitor left to wait for is the session's.
			session.resultByPath(get, new MockResponse().response, uri(0));
			final MockResponse res = new MockResponse();
			final Thread reader;
			synchronized (session) {
				reader = Thread.ofPlatform().start(() -> {
					try {
						session.resultByPath(get, res.response, uri(0));
					} catch (final Exception e) {
						res.status = -1;
					}
				});
				final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
				while (reader.getState() != Thread.State.BLOCKED && reader.isAlive() && System.nanoTime() < deadline) {
					Thread.sleep(1);
				}
				assertEquals(Thread.State.BLOCKED, reader.getState(), "結果を鍵の外で引いた");
			}
			reader.join();
			assertEquals(200, res.status);
			assertEquals("wOF2", res.bytes.toString(StandardCharsets.ISO_8859_1));
		} finally {
			session.close();
		}
	}

	/** A closed result leaves only its registered file, which the session deletes when it closes. */
	@Test
	void noWorkingFileStaysBehind() throws Exception {
		final java.io.File tmp = new java.io.File(System.getProperty("java.io.tmpdir"));
		final java.io.FileFilter working = f -> f.getName().matches("copper-rest-result-\\d+\\.dat");
		final int before = tmp.listFiles(working).length;
		final StreamingEngine engine = new StreamingEngine(50);
		final RestSession session = new RestSession(engine, true, false, 60000L, ConversionGate.UNLIMITED);
		try {
			assertTrue(session.transcode(request("X", Map.of("rest.async", "true")), new MockResponse().response));
			assertTrue(engine.done.await(10, TimeUnit.SECONDS), "変換が終わらない");
			final MockResponse res = new MockResponse();
			session.resultByPath(request("", Map.of()), res.response, uri(49));
			assertEquals(200, res.status);
		} finally {
			session.close();
		}
		assertEquals(before, tmp.listFiles(working).length, "作業用の一時ファイルが残った");
	}

	private static String uri(final int i) {
		return String.format("items/0002/assets/fonts/font-%05d.woff2", i);
	}

	private static HttpServletRequest request(final String body, final Map<String, String> params) throws Exception {
		final byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
		final ByteArrayInputStream in = new ByteArrayInputStream(bytes);
		final ServletInputStream input = new ServletInputStream() {
			public int read() throws IOException {
				return in.read();
			}

			public boolean isFinished() {
				return in.available() == 0;
			}

			public boolean isReady() {
				return true;
			}

			public void setReadListener(final ReadListener listener) {
				// Unused
			}
		};
		final Map<String, Object> attributes = new HashMap<>();
		final HttpServletRequest req = (HttpServletRequest) Proxy.newProxyInstance(
				RestResultWhileConvertingTest.class.getClassLoader(), new Class<?>[] { HttpServletRequest.class },
				(proxy, method, args) -> {
					switch (method.getName()) {
					case "getMethod":
						return "POST";
					case "getContentType":
						return "text/html";
					case "getContentLength":
						return bytes.length;
					case "getContentLengthLong":
						return (long) bytes.length;
					case "getCharacterEncoding":
						return StandardCharsets.UTF_8.name();
					case "getInputStream":
						return input;
					case "getHeader":
						return "Content-Length".equals(args[0]) ? String.valueOf(bytes.length) : null;
					case "getParameter":
						return params.get(args[0]);
					case "getParameterNames":
						return Collections.enumeration(params.keySet());
					case "getParameterValues":
						return params.containsKey(args[0]) ? new String[] { params.get(args[0]) } : null;
					case "getParameterMap": {
						final Map<String, String[]> map = new HashMap<>();
						params.forEach((k, v) -> map.put(k, new String[] { v }));
						return map;
					}
					case "setAttribute":
						attributes.put((String) args[0], args[1]);
						return null;
					case "getAttribute":
						return attributes.get(args[0]);
					case "removeAttribute":
						attributes.remove(args[0]);
						return null;
					case "toString":
						return "MockHttpServletRequest";
					case "hashCode":
						return System.identityHashCode(proxy);
					case "equals":
						return proxy == args[0];
					default:
						return defaultValue(method.getReturnType());
					}
				});
		new RestRequest(req);
		return req;
	}

	private static Object defaultValue(final Class<?> type) {
		if (type == boolean.class) {
			return false;
		}
		if (type == int.class) {
			return 0;
		}
		if (type == long.class) {
			return 0L;
		}
		return null;
	}

	private static final class MockResponse {
		final StringWriter body = new StringWriter();
		final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		int status = 200;
		final HttpServletResponse response;

		MockResponse() {
			final PrintWriter writer = new PrintWriter(this.body);
			final ServletOutputStream output = new ServletOutputStream() {
				public void write(final int b) {
					MockResponse.this.bytes.write(b);
				}

				public boolean isReady() {
					return true;
				}

				public void setWriteListener(final WriteListener listener) {
					// Unused
				}
			};
			this.response = (HttpServletResponse) Proxy.newProxyInstance(
					RestResultWhileConvertingTest.class.getClassLoader(), new Class<?>[] { HttpServletResponse.class },
					(proxy, method, args) -> {
						switch (method.getName()) {
						case "getWriter":
							return writer;
						case "getOutputStream":
							return output;
						case "setStatus":
						case "sendError":
							this.status = (Integer) args[0];
							return null;
						case "getStatus":
							return this.status;
						case "toString":
							return "MockHttpServletResponse";
						case "hashCode":
							return System.identityHashCode(proxy);
						case "equals":
							return proxy == args[0];
						default:
							return defaultValue(method.getReturnType());
						}
					});
		}
	}

	/** A conversion that closes many small results one after another, as a book streamed page by page does. */
	private static final class StreamingEngine implements CTISession {
		final CountDownLatch done = new CountDownLatch(1);
		/** Number of results closed so far: results 0 to closed - 1 can be read. */
		final AtomicInteger closed = new AtomicInteger();
		volatile boolean finished;
		private final int count;
		private Results results;

		StreamingEngine(final int count) {
			this.count = count;
		}

		public void transcode(final Source source) throws IOException {
			try (InputStream in = source.getInputStream()) {
				in.readAllBytes();
			}
			try {
				final byte[] b = "wOF2".getBytes(StandardCharsets.ISO_8859_1);
				for (int i = 0; i < this.count; ++i) {
					final SourceMetadata meta = new SimpleSourceMetadata(URI.create(uri(i)), "font/woff2", null, -1L);
					final FragmentedOutput out = this.results.nextBuilder(meta);
					out.addFragment();
					out.write(0, b, 0, b.length);
					out.finishFragment(0);
					out.close();
					this.closed.incrementAndGet();
				}
			} finally {
				this.finished = true;
				this.done.countDown();
			}
		}

		public void setResults(final Results results) {
			this.results = results;
		}

		public void setMessageHandler(final MessageHandler messageHandler) {
			// Unused
		}

		public void setSourceResolver(final SourceResolver resolver) {
			// Unused
		}

		public void abort(final byte mode) {
			// Unused
		}

		public void reset() {
			// Unused
		}

		public void close() {
			// Unused
		}

		public InputStream getServerInfo(final URI uri) {
			return null;
		}

		public void setProgressListener(final ProgressListener progressListener) {
			// Reports no progress
		}

		public void property(final String name, final String value) {
			// Unused
		}

		public OutputStream resource(final SourceMetadata metaSource) {
			throw new UnsupportedOperationException();
		}

		public void resource(final Source source) {
			throw new UnsupportedOperationException();
		}

		public OutputStream transcode(final SourceMetadata metaSource) {
			throw new UnsupportedOperationException();
		}

		public void transcode(final URI uri) {
			throw new UnsupportedOperationException();
		}

		public void setContinuous(final boolean continuous) {
			// Unused
		}

		public void join() {
			// Unused
		}
	}
}
