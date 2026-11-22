package jp.cssj.server.rest;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import javax.servlet.ReadListener;
import javax.servlet.ServletInputStream;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.HttpSession;

import jp.cssj.cti2.CTIDriver;
import jp.cssj.cti2.CTISession;
import jp.cssj.cti2.TranscoderException;
import jp.cssj.cti2.helpers.CTIMessageCodes;
import jp.cssj.cti2.message.MessageHandler;
import jp.cssj.cti2.progress.ProgressListener;
import jp.cssj.cti2.results.Results;
import net.zamasoft.zstream.resolver.Source;
import net.zamasoft.zstream.resolver.SourceMetadata;
import net.zamasoft.zstream.resolver.SourceResolver;

/** Requests, responses and conversion engines for the tests of the REST servlet and its sessions. */
final class RestTestSupport {
	private static final String BOUNDARY = "cti-test-boundary";

	private RestTestSupport() {
		// Static members only
	}

	/** Waits up to ten seconds for a condition that another thread brings about. */
	static void await(final BooleanSupplier condition, final String message) throws InterruptedException {
		final long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
		while (!condition.getAsBoolean()) {
			if (System.nanoTime() > until) {
				throw new AssertionError(message);
			}
			Thread.sleep(10);
		}
	}

	/** One part of a multipart request: a form field, or a file if it has a file name. */
	record Part(String name, String fileName, String content) {
	}

	/** A request under construction. Its body is sent as it is, unless it is made of parts. */
	static final class Request {
		private final Map<String, String> params = new HashMap<>();
		private final Map<String, String> headers = new HashMap<>();
		private String path = "/transcode";
		private String contentType = "text/html";
		private String httpSessionId = null;
		private byte[] body = new byte[0];

		static Request of(final String body) {
			final Request request = new Request();
			request.body = body.getBytes(StandardCharsets.UTF_8);
			return request;
		}

		static Request multipart(final Part... parts) {
			final StringBuilder body = new StringBuilder();
			for (final Part part : parts) {
				body.append("--").append(BOUNDARY).append("\r\n");
				body.append("Content-Disposition: form-data; name=\"").append(part.name()).append('"');
				if (part.fileName() != null) {
					body.append("; filename=\"").append(part.fileName()).append("\"\r\n");
					body.append("Content-Type: text/html");
				}
				body.append("\r\n\r\n").append(part.content()).append("\r\n");
			}
			body.append("--").append(BOUNDARY).append("--\r\n");
			final Request request = Request.of(body.toString());
			request.contentType = "multipart/form-data; boundary=" + BOUNDARY;
			return request;
		}

		Request param(final String name, final String value) {
			this.params.put(name, value);
			return this;
		}

		Request header(final String name, final String value) {
			this.headers.put(name, value);
			return this;
		}

		Request path(final String path) {
			this.path = path;
			return this;
		}

		Request httpSession(final String id) {
			this.httpSessionId = id;
			return this;
		}

		/** The request as a session receives it from the servlet, which has parsed its parameters. */
		HttpServletRequest parsed() throws Exception {
			final HttpServletRequest req = this.build();
			new RestRequest(req);
			return req;
		}

		/** The request as the servlet receives it. */
		HttpServletRequest build() {
			final byte[] bytes = this.body;
			final ByteArrayInputStream in = new ByteArrayInputStream(bytes);
			final ServletInputStream input = new ServletInputStream() {
				public int read() {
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
			final String sessionId = this.httpSessionId;
			final HttpSession httpSession = sessionId == null ? null
					: (HttpSession) Proxy.newProxyInstance(RestTestSupport.class.getClassLoader(),
							new Class<?>[] { HttpSession.class }, (proxy, method, args) -> {
								switch (method.getName()) {
								case "getId":
									return sessionId;
								case "toString":
									return "MockHttpSession";
								case "hashCode":
									return System.identityHashCode(proxy);
								case "equals":
									return proxy == args[0];
								default:
									return defaultValue(method.getReturnType());
								}
							});
			final Map<String, Object> attributes = new HashMap<>();
			return (HttpServletRequest) Proxy.newProxyInstance(RestTestSupport.class.getClassLoader(),
					new Class<?>[] { HttpServletRequest.class }, (proxy, method, args) -> {
						switch (method.getName()) {
						case "getRemoteAddr":
							return "127.0.0.1";
						case "getMethod":
							return "POST";
						case "getPathInfo":
							return this.path;
						case "getSession":
							return httpSession;
						case "getContentType":
							return this.contentType;
						case "getContentLength":
							return bytes.length;
						case "getContentLengthLong":
							return (long) bytes.length;
						case "getCharacterEncoding":
							return StandardCharsets.UTF_8.name();
						case "getInputStream":
							return input;
						case "getHeader":
							return "Content-Length".equals(args[0]) ? String.valueOf(bytes.length)
									: this.headers.get(args[0]);
						case "getParameter":
							return this.params.get(args[0]);
						case "getParameterNames":
							return Collections.enumeration(this.params.keySet());
						case "getParameterValues":
							return this.params.containsKey(args[0]) ? new String[] { this.params.get(args[0]) }
									: null;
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
		}
	}

	/** A response that keeps its status and what is written to it. */
	static final class Response {
		final StringWriter body = new StringWriter();
		final HttpServletResponse response;
		volatile int status = HttpServletResponse.SC_OK;

		Response() {
			this.response = (HttpServletResponse) Proxy.newProxyInstance(RestTestSupport.class.getClassLoader(),
					new Class<?>[] { HttpServletResponse.class }, (proxy, method, args) -> {
						switch (method.getName()) {
						case "setStatus":
							this.status = (Integer) args[0];
							return null;
						case "getStatus":
							return this.status;
						case "getWriter":
							return new PrintWriter(this.body);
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

	/**
	 * A conversion engine session that reads its input and writes nothing. With {@link #hold} a conversion goes on
	 * until it is released; with {@link #stopOnAbort} an abort releases it, as an abort stops a real conversion; with
	 * {@link #fail} it fails after reading. Records what is asked of it, in order.
	 */
	static class Engine implements CTISession {
		final Semaphore entered = new Semaphore(0);
		final Semaphore release = new Semaphore(0);
		final List<String> events = new CopyOnWriteArrayList<>();
		final AtomicInteger completed = new AtomicInteger();
		final AtomicInteger aborts = new AtomicInteger();
		final AtomicInteger resets = new AtomicInteger();
		final AtomicInteger closed = new AtomicInteger();
		final AtomicInteger running = new AtomicInteger();
		final AtomicInteger mostRunning = new AtomicInteger();
		volatile boolean hold;
		volatile boolean stopOnAbort;
		volatile boolean fail;

		public void transcode(final Source source) throws IOException, TranscoderException {
			this.mostRunning.accumulateAndGet(this.running.incrementAndGet(), Math::max);
			this.entered.release();
			try {
				try (InputStream in = source.getInputStream()) {
					in.readAllBytes();
				}
				if (this.hold) {
					try {
						if (!this.release.tryAcquire(30, TimeUnit.SECONDS)) {
							throw new IOException("The test did not release the conversion");
						}
					} catch (final InterruptedException e) {
						Thread.currentThread().interrupt();
						throw new IOException(e);
					}
				}
				if (this.fail) {
					throw new TranscoderException(TranscoderException.STATE_BROKEN, CTIMessageCodes.ERROR_IO,
							new String[] { "boom" }, "I/O error. boom");
				}
				this.completed.incrementAndGet();
			} finally {
				this.running.decrementAndGet();
				this.events.add("end");
			}
		}

		public void abort(final byte mode) {
			this.aborts.incrementAndGet();
			this.events.add("abort");
			if (this.stopOnAbort) {
				this.release.release();
			}
		}

		public void reset() {
			this.resets.incrementAndGet();
			this.events.add("reset");
		}

		public void close() {
			this.closed.incrementAndGet();
			this.events.add("close");
		}

		public void setContinuous(final boolean continuous) throws IOException {
			// Unused
		}

		public void setSourceResolver(final SourceResolver resolver) {
			// Unused
		}

		public void setResults(final Results results) {
			// Produces no output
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

		public void join() {
			// Unused
		}
	}

	/** A driver that hands out the engine sessions prepared for it, in order, and new ones after that. */
	static final class Driver implements CTIDriver {
		final List<Engine> sessions = new CopyOnWriteArrayList<>();
		private final Deque<Engine> prepared = new ConcurrentLinkedDeque<>();

		Driver prepare(final Engine engine) {
			this.prepared.add(engine);
			return this;
		}

		public boolean match(final URI uri) {
			return true;
		}

		public CTISession getSession(final URI uri, final Map<String, String> props) {
			Engine engine = this.prepared.poll();
			if (engine == null) {
				engine = new Engine();
			}
			this.sessions.add(engine);
			return engine;
		}
	}
}
