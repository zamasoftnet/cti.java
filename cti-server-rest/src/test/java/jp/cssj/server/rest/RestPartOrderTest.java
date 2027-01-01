package jp.cssj.server.rest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.Test;

import jp.cssj.cti2.TranscoderException;
import jp.cssj.server.ConversionGate;
import jp.cssj.server.rest.RestTestSupport.Driver;
import jp.cssj.server.rest.RestTestSupport.Engine;
import jp.cssj.server.rest.RestTestSupport.Part;
import jp.cssj.server.rest.RestTestSupport.Request;
import jp.cssj.server.rest.RestTestSupport.Response;
import net.zamasoft.zstream.resolver.Source;
import net.zamasoft.zstream.resolver.SourceMetadata;

/** What a part of a multipart request says about the session and about the resource it belongs to. */
class RestPartOrderTest {
	/** Keeps the URI, type and encoding of everything it is sent. */
	private static class Recorder extends Engine {
		final List<String> sent = new CopyOnWriteArrayList<>();

		private void add(final String kind, final SourceMetadata data) throws IOException {
			this.sent.add(kind + " " + data.getURI() + " " + data.getMimeType() + " " + data.getEncoding());
		}

		@Override
		public OutputStream resource(final SourceMetadata data) {
			try {
				this.add("resource", data);
			} catch (final IOException e) {
				throw new IllegalStateException(e);
			}
			return new ByteArrayOutputStream();
		}

		@Override
		public void resource(final Source source) {
			try {
				this.add("resource", source);
			} catch (final IOException e) {
				throw new IllegalStateException(e);
			}
		}

		@Override
		public void transcode(final Source source) throws IOException, TranscoderException {
			this.add("main", source);
			super.transcode(source);
		}
	}

	private static final Part[] RESOURCE_THEN_FILE = { new Part("rest.uri", null, "a.css"), new Part("rest.mimeType", null, "text/css"),
			new Part("rest.encoding", null, "Shift_JIS"), new Part("rest.resource", null, "p{}") };

	private static Request request(final Part[] first, final Part last) {
		final Part[] parts = Arrays.copyOf(first, first.length + 1);
		parts[first.length] = last;
		return Request.multipart(parts);
	}

	/** The URI, type and encoding given for a resource sent as a field were taken for the file after it too. */
	@Test
	void attributesOfAFieldAreNotThoseOfTheNextFile() throws Exception {
		final Recorder main = new Recorder();
		final RestSession session = new RestSession(main, false, false, 60000L, ConversionGate.UNLIMITED);
		assertTrue(session.transcode(request(RESOURCE_THEN_FILE, new Part("rest.main", "b.html", "<p>B")).parsed(), new Response().response));
		assertEquals(List.of("resource a.css text/css Shift_JIS", "main b.html text/html null"), main.sent);
		session.close();

		final Recorder resources = new Recorder();
		final RestSession second = new RestSession(resources, false, false, 60000L, ConversionGate.UNLIMITED);
		second.resources(request(RESOURCE_THEN_FILE, new Part("rest.resource", "b.html", "<p>B")).path("/resources").parsed(), new Response().response);
		assertEquals(List.of("resource a.css text/css Shift_JIS", "resource b.html text/html null"), resources.sent);
		second.close();
	}

	private static Response serve(final Driver driver, final Request request) throws Exception {
		final RestServlet servlet = new RestServlet();
		servlet.setDriver(driver);
		final Response response = new Response();
		servlet.service(request.build(), response.response);
		return response;
	}

	/** The files before it had gone to a session of the request's own, which took the result with it. */
	@Test
	void sessionNamedAfterAFileIsRefused() throws Exception {
		final Engine engine = new Engine();
		final Response response = serve(new Driver().prepare(engine), Request.multipart(new Part("rest.main", "b.html", "<p>B"),
				new Part("rest.id", null, "5"), new Part("rest.async", null, "true")));
		assertEquals(400, response.status);
		assertTrue(response.body.toString().contains("3015") && response.body.toString().contains("rest.id"), response.body.toString());
		assertEquals(0, engine.completed.get());
		assertEquals(1, engine.closed.get());
	}

	@Test
	void emptySessionNameAfterAFileIsNone() throws Exception {
		final Engine engine = new Engine();
		assertEquals(200, serve(new Driver().prepare(engine), Request.multipart(new Part("rest.main", "b.html", "<p>B"), new Part("rest.id", null, " "))).status);
		assertEquals(1, engine.completed.get());
	}

	/** Nobody can ask for the result of a session without a name: it answered that all was well, and stopped the conversion. */
	@Test
	void asynchronousConversionNeedsASession() throws Exception {
		final Engine engine = new Engine();
		final Response response = serve(new Driver().prepare(engine), Request.multipart(new Part("rest.async", null, "true"), new Part("rest.main", "b.html", "<p>B")));
		assertTrue(response.body.toString().contains("3012"), response.body.toString());
		assertEquals(0, engine.completed.get());
		assertEquals(1, engine.closed.get());
	}

	/** The session of the request may be named again, and in a request handed on without the servlet's choice. */
	@Test
	void sameSessionMayBeNamedAgain() throws Exception {
		final RestRequest request = RestRequest.getRestRequest(Request.of("").parsed());
		request.checkSessionId("5");
		request.setSession("5", false);
		request.checkSessionId(" 5 ");
		assertThrows(LateSessionException.class, () -> request.checkSessionId("6"));
	}
}
