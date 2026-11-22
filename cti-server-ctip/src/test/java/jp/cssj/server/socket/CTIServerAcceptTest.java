package jp.cssj.server.socket;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

/**
 * The listener goes on accepting after an accept has failed. The first failure, for one a moment without free file
 * descriptors, used to end the accept loop for good, while the process went on and looked healthy.
 */
class CTIServerAcceptTest {
	@Test
	void listenerServesConnectionsAfterAFailedAccept() throws Exception {
		final AtomicInteger accepts = new AtomicInteger();
		final CTIServer server = new CTIServer() {
			@Override
			Socket acceptConnection(final ServerSocket serverSocket) throws IOException {
				if (accepts.getAndIncrement() == 0) {
					// What accept() reports when the process is out of file descriptors
					throw new SocketException("Too many open files");
				}
				return super.acceptConnection(serverSocket);
			}
		};
		final int port = freePort();
		final Properties props = new Properties();
		props.setProperty("jp.cssj.cssjd.port", String.valueOf(port));
		props.setProperty("jp.cssj.cssjd.maxThreads", "1");
		props.setProperty("jp.cssj.cssjd.timeout", "5");
		server.setConfigFile(new File("."), props);
		server.setProtocolHandlers(new ProtocolHandler[] { new GreetingProtocolHandler() });
		server.startup();
		try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
			socket.setSoTimeout(5000);
			final OutputStream out = socket.getOutputStream();
			out.write("TEST\n".getBytes(StandardCharsets.US_ASCII));
			out.flush();
			final BufferedReader reader = new BufferedReader(
					new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
			assertEquals("hello", reader.readLine(), "the connection made after the failed accept was not served");
			assertTrue(accepts.get() >= 2, "the failing accept was not tried");
		} finally {
			server.shutdown();
		}
	}

	private static int freePort() throws IOException {
		try (ServerSocket socket = new ServerSocket(0)) {
			socket.setReuseAddress(true);
			return socket.getLocalPort();
		}
	}

	private static final class GreetingProtocolHandler implements ProtocolHandler {
		public boolean accepts(final String firstLine) {
			return firstLine.equals("TEST");
		}

		public ProtocolProcessor newProcesor() {
			return new ProtocolProcessor() {
				public void process(final Socket socket, final InputStream in, final OutputStream out,
						final String firstLine) throws IOException {
					out.write("hello\n".getBytes(StandardCharsets.UTF_8));
					out.flush();
				}

				public void message(final short code, final String[] args, final String message) {
					// The test protocol sends no messages
				}

				public void close() {
					// The server owns the socket
				}
			};
		}
	}
}
