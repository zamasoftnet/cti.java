package jp.cssj.server.rest;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import javax.servlet.ReadListener;
import javax.servlet.ServletInputStream;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.HttpSession;

import org.junit.jupiter.api.Test;

import jp.cssj.cti2.CTIDriver;
import jp.cssj.cti2.CTISession;
import jp.cssj.cti2.message.MessageHandler;
import jp.cssj.cti2.progress.ProgressListener;
import jp.cssj.cti2.results.Results;
import net.zamasoft.zstream.resolver.Source;
import net.zamasoft.zstream.resolver.SourceMetadata;
import net.zamasoft.zstream.resolver.SourceResolver;

/**
 * The session that the servlet makes for one conversion without a REST session is closed when the request ends, also
 * when the request carries an HTTP session that has no REST session behind it (one that was closed, for one). The
 * servlet took the id of the HTTP session for a sign that the session was not its own, and left it open.
 */
class RestTemporarySessionTest {

	@Test
	void temporarySessionIsClosedWhenTheRequestCarriesAnHttpSession() throws Exception {
		final Engine engine = new Engine();
		this.convert(engine, true);
		assertEquals(1, engine.completed.get(), "the document was not converted");
		assertEquals(1, engine.closed.get(), "the temporary session was left open");
	}

	@Test
	void temporarySessionIsClosedWithoutAnHttpSession() throws Exception {
		final Engine engine = new Engine();
		this.convert(engine, false);
		assertEquals(1, engine.completed.get(), "the document was not converted");
		assertEquals(1, engine.closed.get(), "the temporary session was left open");
	}

	private void convert(final Engine engine, final boolean httpSession) throws Exception {
		final RestServlet servlet = new RestServlet();
		servlet.setDriver(engine);
		servlet.service(request("<p>OK</p>", httpSession), response());
	}

	private static HttpServletRequest request(final String body, final boolean withHttpSession) {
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
		final HttpSession httpSession = (HttpSession) Proxy.newProxyInstance(
				RestTemporarySessionTest.class.getClassLoader(), new Class<?>[] { HttpSession.class },
				(proxy, method, args) -> {
					switch (method.getName()) {
					case "getId":
						return "http-session-1";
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
		return (HttpServletRequest) Proxy.newProxyInstance(RestTemporarySessionTest.class.getClassLoader(),
				new Class<?>[] { HttpServletRequest.class }, (proxy, method, args) -> {
					switch (method.getName()) {
					case "getRemoteAddr":
						return "127.0.0.1";
					case "getMethod":
						return "POST";
					case "getPathInfo":
						return "/transcode";
					case "getSession":
						return withHttpSession ? httpSession : null;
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
					case "getParameterNames":
						return Collections.emptyEnumeration();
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

	private static HttpServletResponse response() {
		final PrintWriter writer = new PrintWriter(new StringWriter());
		return (HttpServletResponse) Proxy.newProxyInstance(RestTemporarySessionTest.class.getClassLoader(),
				new Class<?>[] { HttpServletResponse.class }, (proxy, method, args) -> {
					switch (method.getName()) {
					case "getWriter":
						return writer;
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

	/** A driver whose one session reads the document, and counts its conversions and its closes. */
	private static final class Engine implements CTIDriver, CTISession {
		final AtomicInteger completed = new AtomicInteger();
		final AtomicInteger closed = new AtomicInteger();

		public boolean match(final URI uri) {
			return true;
		}

		public CTISession getSession(final URI uri, final Map<String, String> props) {
			return this;
		}

		public void transcode(final Source source) throws IOException {
			try (InputStream in = source.getInputStream()) {
				in.readAllBytes();
			}
			this.completed.incrementAndGet();
		}

		public void close() {
			this.closed.incrementAndGet();
		}

		public void setSourceResolver(final SourceResolver resolver) {
			// Unused
		}

		public void setResults(final Results results) {
			// Produces no output
		}

		public void abort(final byte mode) {
			// Unused
		}

		public void reset() {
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
