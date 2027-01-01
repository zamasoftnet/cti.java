package jp.cssj.server.rest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import jp.cssj.server.ConversionGate;
import jp.cssj.server.rest.RestTestSupport.Engine;
import jp.cssj.server.rest.RestTestSupport.Part;
import jp.cssj.server.rest.RestTestSupport.Request;
import jp.cssj.server.rest.RestTestSupport.Response;

/**
 * A resource URI that cannot be parsed falls back to the current URI, with a warning for a session that keeps its
 * messages. A session made for one conversion keeps none: the warning ran into the missing message list, and the
 * conversion ended in an unexpected error.
 */
class RestBadResourceUriTest {

	@Test
	void documentWithABadUriIsConvertedWithoutASession() throws Exception {
		final Engine engine = new Engine();
		// As the servlet makes it for a conversion without a session: no message list
		final RestSession session = new RestSession(engine, false, false, 60000L, ConversionGate.UNLIMITED);

		assertTrue(session.transcode(
				Request.multipart(new Part("rest.uri", null, "http://"), new Part("rest.main", null, "<p>x</p>")).parsed(),
				new Response().response));

		assertEquals(1, engine.completed.get(), "the document was not converted");
		session.close();
	}

	@Test
	void documentWithABadUriIsConvertedAndWarnedAboutInASession() throws Exception {
		final Engine engine = new Engine();
		final RestSession session = new RestSession(engine, true, false, 60000L, ConversionGate.UNLIMITED);

		assertTrue(session.transcode(
				Request.multipart(new Part("rest.uri", null, "http://"), new Part("rest.main", null, "<p>x</p>")).parsed(),
				new Response().response));

		assertEquals(1, engine.completed.get(), "the document was not converted");
		final Response messages = new Response();
		session.messages(Request.of("").path("/messages").parsed(), messages.response);
		assertTrue(messages.body.toString().contains("<message code=\"2001\""),
				"the bad URI was not warned about: " + messages.body);
		session.close();
	}
}
