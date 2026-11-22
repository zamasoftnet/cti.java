package jp.cssj.driver.rest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.StringReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;

/**
 * The answers of the REST server are parsed without a document type declaration.
 *
 * <p>
 * The server is whatever the user of the client names, so its answers are not trusted. The parser used to be a
 * default {@code DocumentBuilder}: an answer to {@code open} that declared an external entity had the entity
 * expanded (a local file read) into the session ID, which the client then sent back to the server as
 * {@code rest.id} with its next request.
 * </p>
 *
 * <p>
 * The peer is a scripted HTTP server on the loopback address: it records every request line and answers
 * {@code open} with the given document and everything else with "OK".
 * </p>
 */
@Timeout(60)
class RestSessionAnswerParserTest {
	private static final String OK = "<?xml version=\"1.0\"?>\n<response>\n<message code=\"1011\">OK</message>\n</response>\n";

	@Test
	void anAnswerWithAnExternalEntityIsRefusedAndTheEntityIsNotExpanded(@TempDir final Path dir) throws Exception {
		final String canary = "QA_CANARY_4711";
		final Path file = dir.resolve("canary.txt");
		Files.write(file, canary.getBytes(StandardCharsets.UTF_8));
		final String answer = "<?xml version=\"1.0\"?>\n<!DOCTYPE response [\n  <!ENTITY qa SYSTEM \"" + file.toUri()
				+ "\">\n]>\n<response><message code=\"1012\">&qa;</message></response>\n";
		try (FakeServer server = new FakeServer(answer)) {
			RestSession session = null;
			try {
				session = new RestSession(server.uri(), null, null);
			} catch (final IOException e) {
				// refused, as it must be
			}
			if (session != null) {
				// Not refused. Let the session send its ID back, so that the requests below show what leaked.
				try {
					session.close();
				} catch (final IOException e) {
					// only the request matters
				}
			}
			final List<String> requests = server.requests();
			for (final String request : requests) {
				assertFalse(request.contains(canary), "the external entity was expanded and sent back: " + request);
			}
			assertNull(session, "an answer with a DOCTYPE opened a session; requests: " + requests);
		}
	}

	@Test
	void anInternalEntityIsRefusedToo() {
		final String answer = "<!DOCTYPE response [<!ENTITY e \"expanded\">]>"
				+ "<response><message code=\"1012\">&e;</message></response>";
		assertThrows(SAXException.class,
				() -> RestSession.newResponseParser().parse(new InputSource(new StringReader(answer))));
	}

	@Test
	void anOrdinaryAnswerOpensTheSession() throws Exception {
		final String answer = "<?xml version=\"1.0\"?>\n<response>\n<message code=\"1012\">1a2b3c4d</message>\n</response>\n";
		try (FakeServer server = new FakeServer(answer)) {
			try (RestSession session = new RestSession(server.uri(), null, null)) {
				assertEquals("1a2b3c4d", session.sessionId);
			}
			final List<String> requests = server.requests();
			assertTrue(requests.get(requests.size() - 1).startsWith("GET /close?rest.id=1a2b3c4d"),
					"close names the session: " + requests);
		}
	}

	/** Answers {@code open} with the given document and every other request with "OK". */
	private static final class FakeServer implements Runnable, AutoCloseable {
		private final ServerSocket listener;
		private final String openAnswer;
		private final List<String> requests = Collections.synchronizedList(new ArrayList<String>());

		FakeServer(final String openAnswer) throws IOException {
			this.openAnswer = openAnswer;
			this.listener = new ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"));
			final Thread thread = new Thread(this, "fake-rest-server");
			thread.setDaemon(true);
			thread.start();
		}

		URI uri() {
			return URI.create("http://127.0.0.1:" + this.listener.getLocalPort() + "/");
		}

		/** The request lines received so far. */
		List<String> requests() {
			synchronized (this.requests) {
				return new ArrayList<String>(this.requests);
			}
		}

		@Override
		public void run() {
			while (!this.listener.isClosed()) {
				try (Socket socket = this.listener.accept()) {
					final BufferedReader in = new BufferedReader(
							new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1));
					final String requestLine = in.readLine();
					if (requestLine == null) {
						continue;
					}
					this.requests.add(requestLine);
					// The requests of these tests are GET: the header ends the request
					for (String line = in.readLine(); line != null && !line.isEmpty(); line = in.readLine()) {
						// skip the header
					}
					final String[] parts = requestLine.split(" ");
					final boolean open = parts.length > 1 && parts[1].startsWith("/open?");
					final byte[] body = (open ? this.openAnswer : OK).getBytes(StandardCharsets.UTF_8);
					final OutputStream out = socket.getOutputStream();
					out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/xml; charset=UTF-8\r\nContent-Length: "
							+ body.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
					out.write(body);
					out.flush();
				} catch (final IOException e) {
					// The listener was closed, or a client went away: the loop condition decides
				}
			}
		}

		@Override
		public void close() throws IOException {
			this.listener.close();
		}
	}
}
