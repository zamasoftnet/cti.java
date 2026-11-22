package jp.cssj.server.rest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import javax.servlet.ReadListener;
import javax.servlet.ServletInputStream;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.junit.jupiter.api.Test;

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
 * What a REST session holds for a conversion (its reservation, its permit, its input, its result files) ends with the
 * conversion, however the conversion ends.
 */
class RestSessionLifecycleTest {

	/**
	 * A synchronous conversion whose output file cannot be created leaves the session free and returns its permit.
	 * The file was created outside the cleanup of the conversion: the session stayed busy and kept the permit.
	 */
	@Test
	void failureToCreateTheOutputFileEndsTheReservation() throws Exception {
		final ConversionGate gate = new ConversionGate(1);
		final Engine engine = new Engine();
		final AtomicBoolean fail = new AtomicBoolean(true);
		final RestSession session = new RestSession(engine, false, false, 60000L, gate) {
			@Override
			File createSpoolFile() throws IOException {
				if (fail.get()) {
					throw new IOException("No space left on device");
				}
				return super.createSpoolFile();
			}
		};
		assertThrows(IOException.class,
				() -> session.transcode(new MockRequest("A").build(), new MockResponse().response));
		assertEquals(0, gate.running(), "the failed conversion kept its permit");

		fail.set(false);
		assertTrue(session.transcode(new MockRequest("B").build(), new MockResponse().response));
		assertEquals(1, engine.completed.get());
		assertEquals(0, gate.running());
		session.close();
	}

	/**
	 * A conversion that starts while the previous one is finishing does not take over the previous one's permit. The
	 * previous one marked the session idle first and returned its permit afterwards; a conversion that began in
	 * between ran on that permit, and then without any.
	 */
	@Test
	void finishingConversionDoesNotPassItsPermitToTheNextOne() throws Exception {
		final ConversionGate gate = new ConversionGate(1);
		final Engine engine = new Engine();
		engine.hold = true;
		final RestSession session = new RestSession(engine, false, false, 60000L, gate);
		assertTrue(session.transcode(new MockRequest("A").async().build(), new MockResponse().response));
		assertTrue(engine.entered.tryAcquire(5, TimeUnit.SECONDS), "the first conversion did not start");
		final Thread first = engine.worker;

		boolean accepted;
		synchronized (session) {
			// The first conversion ends; its cleanup waits for the session's lock, which this thread holds.
			engine.release.release();
			final long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
			while (first.getState() != Thread.State.BLOCKED && first.isAlive() && System.nanoTime() < until) {
				Thread.sleep(1);
			}
			assertEquals(Thread.State.BLOCKED, first.getState(), "the first conversion did not reach its cleanup");
			try {
				accepted = session.transcode(new MockRequest("B").async().build(), new MockResponse().response);
			} catch (final ConversionRefusedException e) {
				accepted = false;
			}
		}
		first.join(5000);
		if (accepted) {
			assertTrue(engine.entered.tryAcquire(5, TimeUnit.SECONDS), "the second conversion did not start");
			assertEquals(1, gate.running(), "the running conversion has no permit");
			engine.release.release();
		}
		awaitRunning(gate, 0);

		// The session and the gate go on.
		assertTrue(session.transcode(new MockRequest("C").async().build(), new MockResponse().response));
		assertTrue(engine.entered.tryAcquire(5, TimeUnit.SECONDS), "the next conversion did not start");
		assertEquals(1, gate.running());
		engine.release.release();
		awaitRunning(gate, 0);
		session.close();
	}

	/**
	 * The result files of an asynchronous conversion are deleted when the next conversion of the session replaces
	 * them. The next conversion replaced the registry of the files and left the files.
	 */
	@Test
	void resultFilesOfThePreviousConversionGoWhenTheNextOneStarts() throws Exception {
		final ConversionGate gate = new ConversionGate(1);
		final Engine engine = new Engine();
		engine.result = "one";
		final RestSession session = new RestSession(engine, false, false, 60000L, gate);
		assertTrue(session.transcode(new MockRequest("A").async().build(), new MockResponse().response));
		awaitRunning(gate, 0);
		final List<File> first = resultFiles(session);
		assertEquals(1, first.size());
		assertTrue(first.get(0).isFile(), "the first result is not there");

		engine.result = "two";
		assertTrue(session.transcode(new MockRequest("B").async().build(), new MockResponse().response));
		awaitRunning(gate, 0);
		final List<File> second = resultFiles(session);
		assertEquals(1, second.size());
		assertTrue(second.get(0).isFile(), "the second result is not there");
		assertFalse(first.get(0).exists(), "the result file of the first conversion was left behind");

		session.close();
		assertFalse(second.get(0).exists(), "the result file of the last conversion was left behind");
	}

	/**
	 * An asynchronous conversion reads a main document sent as the request body after the request has ended. It was
	 * handed the request's stream, which the container closes with the request.
	 */
	@Test
	void asynchronousConversionReadsTheBodyAfterTheRequestHasEnded() throws Exception {
		final ConversionGate gate = new ConversionGate(1);
		final Engine engine = new Engine();
		engine.hold = true;
		final RestSession session = new RestSession(engine, false, false, 60000L, gate);
		final MockRequest request = new MockRequest("<p>BODY</p>").async();
		assertTrue(session.transcode(request.build(), new MockResponse().response));
		request.ended = true;

		engine.release.release();
		awaitRunning(gate, 0);
		assertNull(engine.failure, "the conversion could not read its input");
		assertEquals("<p>BODY</p>", engine.main);
		session.close();
	}

	/**
	 * A conversion waiting for a resource reads the uploaded resource after the upload request has ended. It was
	 * handed the upload request's stream.
	 */
	@Test
	void requestedResourceIsReadAfterTheUploadRequestHasEnded() throws Exception {
		final ConversionGate gate = new ConversionGate(1);
		final Engine engine = new Engine();
		engine.resource = URI.create("theme.css");
		final RestSession session = new RestSession(engine, true, false, 60000L, gate);
		assertTrue(session.transcode(new MockRequest("<p>BODY</p>").async().param("rest.requestResource", "true")
				.build(), new MockResponse().response));
		awaitResourceRequest(session, "theme.css");

		final MockRequest upload = new MockRequest("p { color: red }");
		upload.contentType = "text/css";
		upload.headers.put("X-URI", "theme.css");
		session.resources(upload.build(), new MockResponse().response);
		upload.ended = true;

		assertTrue(engine.resolved.tryAcquire(5, TimeUnit.SECONDS), "the conversion did not get the resource");
		engine.mayRead.release();
		awaitRunning(gate, 0);
		assertNull(engine.failure, "the conversion could not read the resource");
		assertEquals("p { color: red }", engine.resourceRead);
		session.close();
	}

	private static void awaitRunning(final ConversionGate gate, final int expected) throws InterruptedException {
		final long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
		while (gate.running() != expected && System.nanoTime() < until) {
			Thread.sleep(10);
		}
		assertEquals(expected, gate.running());
	}

	/** Waits until {@code /messages} says the conversion is waiting for the client to send {@code uri}. */
	private static void awaitResourceRequest(final RestSession session, final String uri) throws Exception {
		final long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
		String body;
		do {
			final MockResponse res = new MockResponse();
			session.messages(new MockRequest("").build(), res.response);
			body = res.body.toString();
			if (body.contains("<resource uri=\"" + uri + "\"")) {
				return;
			}
			Thread.sleep(10);
		} while (System.nanoTime() < until);
		throw new AssertionError("the conversion did not ask for " + uri + ": " + body);
	}

	/** The result files registered in the session. */
	@SuppressWarnings("unchecked")
	private static List<File> resultFiles(final RestSession session) throws Exception {
		final Field task = RestSession.class.getDeclaredField("transcode");
		task.setAccessible(true);
		final Object transcode = task.get(session);
		final Field results = transcode.getClass().getDeclaredField("uriToResult");
		results.setAccessible(true);
		return new ArrayList<>(((Map<URI, File>) results.get(transcode)).values());
	}

	/**
	 * A request that sends its body as is (not a form). After {@link #ended} is set, its stream fails like the stream
	 * of a request that the container has finished.
	 */
	private static final class MockRequest {
		final Map<String, String> params = new HashMap<>();
		final Map<String, String> headers = new HashMap<>();
		String contentType = "text/html";
		volatile boolean ended = false;
		private final byte[] bytes;

		MockRequest(final String body) {
			this.bytes = body.getBytes(StandardCharsets.UTF_8);
		}

		MockRequest async() {
			return this.param("rest.async", "true");
		}

		MockRequest param(final String name, final String value) {
			this.params.put(name, value);
			return this;
		}

		HttpServletRequest build() throws Exception {
			final ByteArrayInputStream in = new ByteArrayInputStream(this.bytes);
			final ServletInputStream input = new ServletInputStream() {
				public int read() throws IOException {
					if (MockRequest.this.ended) {
						throw new IOException("The request has ended");
					}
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
					RestSessionLifecycleTest.class.getClassLoader(), new Class<?>[] { HttpServletRequest.class },
					(proxy, method, args) -> {
						switch (method.getName()) {
						case "getMethod":
							return "POST";
						case "getContentType":
							return this.contentType;
						case "getContentLength":
							return this.bytes.length;
						case "getContentLengthLong":
							return (long) this.bytes.length;
						case "getCharacterEncoding":
							return StandardCharsets.UTF_8.name();
						case "getInputStream":
							return input;
						case "getHeader":
							return "Content-Length".equals(args[0]) ? String.valueOf(this.bytes.length)
									: this.headers.get(args[0]);
						case "getParameter":
							return this.params.get(args[0]);
						case "getParameterNames":
							return Collections.enumeration(this.params.keySet());
						case "getParameterValues":
							return this.params.containsKey(args[0]) ? new String[] { this.params.get(args[0]) }
									: null;
						case "getParameterMap": {
							final Map<String, String[]> map = new HashMap<>();
							this.params.forEach((k, v) -> map.put(k, new String[] { v }));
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
		final HttpServletResponse response;

		MockResponse() {
			final PrintWriter writer = new PrintWriter(this.body);
			this.response = (HttpServletResponse) Proxy.newProxyInstance(
					RestSessionLifecycleTest.class.getClassLoader(), new Class<?>[] { HttpServletResponse.class },
					(proxy, method, args) -> {
						switch (method.getName()) {
						case "getWriter":
							return writer;
						case "getOutputStream":
							return null;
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

	/**
	 * A conversion that reads its input. With {@link #hold} it reads only once it is released; with {@link #resource}
	 * it asks the resolver for that resource and reads it once it may; with {@link #result} it writes one result.
	 */
	private static final class Engine implements CTISession {
		final Semaphore entered = new Semaphore(0);
		final Semaphore release = new Semaphore(0);
		final Semaphore resolved = new Semaphore(0);
		final Semaphore mayRead = new Semaphore(0);
		final AtomicInteger completed = new AtomicInteger();
		volatile boolean hold;
		volatile URI resource;
		volatile String result;
		volatile Thread worker;
		volatile String main;
		volatile String resourceRead;
		volatile Throwable failure;
		private volatile SourceResolver resolver;
		private volatile Results results;

		public void transcode(final Source source) throws IOException {
			this.worker = Thread.currentThread();
			this.entered.release();
			try {
				if (this.hold) {
					await(this.release);
				}
				try (InputStream in = source.getInputStream()) {
					this.main = new String(in.readAllBytes(), StandardCharsets.UTF_8);
				}
				if (this.resource != null) {
					final Source found = this.resolver.resolve(this.resource);
					try {
						this.resolved.release();
						await(this.mayRead);
						this.resourceRead = new String(found.getInputStream().readAllBytes(),
								StandardCharsets.UTF_8);
					} finally {
						this.resolver.release(found);
					}
				}
				if (this.result != null) {
					final SourceMetadata meta = new SimpleSourceMetadata(URI.create("#1"), "text/plain", null, -1L);
					final FragmentedOutput out = this.results.nextBuilder(meta);
					out.addFragment();
					final byte[] b = this.result.getBytes(StandardCharsets.UTF_8);
					out.write(0, b, 0, b.length);
					out.finishFragment(0);
					out.close();
				}
				this.completed.incrementAndGet();
			} catch (final IOException | RuntimeException e) {
				this.failure = e;
				throw e;
			}
		}

		private static void await(final Semaphore semaphore) throws IOException {
			try {
				if (!semaphore.tryAcquire(30, TimeUnit.SECONDS)) {
					throw new IOException("The test did not release the conversion");
				}
			} catch (final InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new IOException(e);
			}
		}

		public void setSourceResolver(final SourceResolver resolver) {
			this.resolver = resolver;
		}

		public void setResults(final Results results) {
			this.results = results;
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

		public void setMessageHandler(final MessageHandler messageHandler) {
			// Sends no notifications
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
