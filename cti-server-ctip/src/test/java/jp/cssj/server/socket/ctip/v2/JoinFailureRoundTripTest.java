package jp.cssj.server.socket.ctip.v2;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import jp.cssj.cti2.CTIDriver;
import jp.cssj.cti2.CTISession;
import jp.cssj.cti2.TranscoderException;
import jp.cssj.cti2.message.MessageHandler;
import jp.cssj.cti2.progress.ProgressListener;
import jp.cssj.cti2.results.Results;
import jp.cssj.driver.ctip.v2.V2ClientPackets;
import jp.cssj.driver.ctip.v2.V2ServerPackets;
import jp.cssj.server.socket.CTIServer;
import jp.cssj.server.socket.ProtocolHandler;
import net.zamasoft.zstream.resolver.Source;
import net.zamasoft.zstream.resolver.SourceMetadata;
import net.zamasoft.zstream.resolver.SourceResolver;

/**
 * A join that fails: the engine ends a continuous run by throwing from {@code join()} when a document of the run
 * failed inside its conversion (the output was discarded; returning normally would report it as complete). The
 * failure is reported to the client with an ABORT, like a conversion that fails, and the connection goes on. The
 * exception left the request loop instead, and the connection was dropped without an answer.
 */
class JoinFailureRoundTripTest {
	private Engine engine;
	private CTIServer server;
	private int port;

	@BeforeEach
	void start() throws IOException {
		this.engine = new Engine();
		this.port = freePort();
		this.server = new CTIServer();
		final Properties props = new Properties();
		props.setProperty("jp.cssj.cssjd.port", String.valueOf(this.port));
		props.setProperty("jp.cssj.cssjd.maxThreads", "2");
		props.setProperty("jp.cssj.cssjd.timeout", "5");
		this.server.setConfigFile(new File("."), props);
		this.server.setProtocolHandlers(
				new ProtocolHandler[] { new V2ProtocolHandler(URI.create("ctip://fake/"), this.engine) });
		this.server.startup();
	}

	@AfterEach
	void stop() {
		this.server.shutdown();
	}

	@Test
	void failedJoinIsReportedAndTheConnectionGoesOn() throws Exception {
		try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), this.port)) {
			socket.setSoTimeout(5000);
			final OutputStream out = socket.getOutputStream();
			final DataInputStream in = new DataInputStream(socket.getInputStream());
			out.write("CTIP/2.0 UTF-8\nPLAIN: user password\n".getBytes(StandardCharsets.UTF_8));
			out.flush();
			final byte[] ok = new byte[4];
			in.readFully(ok);
			assertEquals("OK \n", new String(ok, StandardCharsets.UTF_8));

			this.engine.joinFailure = new TranscoderException(TranscoderException.STATE_BROKEN, (short) 0x3801,
					new String[] { "arg" }, "the run failed");
			out.write(packet(V2ClientPackets.JOIN, new byte[0]));
			out.flush();

			// ABORT: mode 1 (broken), the code, the message, the argument
			final int length = in.readInt();
			assertEquals(V2ServerPackets.ABORT, in.readByte(), "the failed join was not reported");
			assertEquals(1, in.readByte());
			assertEquals((short) 0x3801, in.readShort());
			assertEquals("the run failed", readString(in));
			assertEquals("arg", readString(in));
			assertEquals(1 + 1 + 2 + (2 + "the run failed".length()) + (2 + "arg".length()), length);

			// The connection is still served
			this.engine.joinFailure = null;
			out.write(startMain());
			out.write(data("next"));
			out.write(packet(V2ClientPackets.EOF, new byte[0]));
			out.flush();
			assertEquals(V2ServerPackets.NEXT, readPacketType(in), "the conversion after the failed join did not run");

			out.write(packet(V2ClientPackets.CLOSE, new byte[0]));
			out.flush();
			assertEquals(-1, in.read(), "the server did not close the connection");
		}
		assertEquals(List.of("next"), this.engine.bodies);
	}

	private static String readString(final DataInputStream in) throws IOException {
		final byte[] bytes = new byte[in.readUnsignedShort()];
		in.readFully(bytes);
		return new String(bytes, StandardCharsets.UTF_8);
	}

	/** Reads one packet of the server, which must have no content, and returns its type. */
	private static byte readPacketType(final DataInputStream in) throws IOException {
		assertEquals(1, in.readInt(), "a packet without content was expected");
		return in.readByte();
	}

	private static byte[] startMain() throws IOException {
		final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		final DataOutputStream out = new DataOutputStream(bytes);
		for (final String field : new String[] { ".", "text/plain", "UTF-8" }) {
			final byte[] b = field.getBytes(StandardCharsets.UTF_8);
			out.writeShort(b.length);
			out.write(b);
		}
		out.writeLong(-1L);
		out.flush();
		return packet(V2ClientPackets.START_MAIN, bytes.toByteArray());
	}

	private static byte[] data(final String text) throws IOException {
		return packet(V2ClientPackets.DATA, text.getBytes(StandardCharsets.UTF_8));
	}

	/** A packet: the length, which counts the type byte, the type, the content. */
	private static byte[] packet(final byte type, final byte[] content) throws IOException {
		final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		final DataOutputStream out = new DataOutputStream(bytes);
		out.writeInt(1 + content.length);
		out.writeByte(type);
		out.write(content);
		out.flush();
		return bytes.toByteArray();
	}

	private static int freePort() throws IOException {
		try (ServerSocket socket = new ServerSocket(0)) {
			socket.setReuseAddress(true);
			return socket.getLocalPort();
		}
	}

	/** A conversion engine that reads the body and returns, and whose join throws {@link #joinFailure} if it is set. */
	private static final class Engine implements CTIDriver, CTISession {
		final List<String> bodies = new CopyOnWriteArrayList<>();
		volatile TranscoderException joinFailure;

		public boolean match(final URI uri) {
			return true;
		}

		public CTISession getSession(final URI uri, final Map<String, String> props) {
			return this;
		}

		public void transcode(final Source source) throws IOException {
			this.bodies.add(new String(source.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
		}

		public void abort(final byte mode) {
			// Not used
		}

		public void reset() {
			// Holds no state
		}

		public InputStream getServerInfo(final URI uri) {
			return null;
		}

		public void setResults(final Results results) {
			// No output
		}

		public void setMessageHandler(final MessageHandler messageHandler) {
			// No notifications
		}

		public void setProgressListener(final ProgressListener progressListener) {
			// No progress updates
		}

		public void property(final String name, final String value) {
			// Not used
		}

		public OutputStream resource(final SourceMetadata metaSource) {
			throw new UnsupportedOperationException();
		}

		public void resource(final Source source) {
			throw new UnsupportedOperationException();
		}

		public void setSourceResolver(final SourceResolver resolver) {
			// Not used
		}

		public OutputStream transcode(final SourceMetadata metaSource) {
			throw new UnsupportedOperationException();
		}

		public void transcode(final URI uri) {
			throw new UnsupportedOperationException();
		}

		public void setContinuous(final boolean continuous) {
			// Not used
		}

		public void join() throws TranscoderException {
			final TranscoderException failure = this.joinFailure;
			if (failure != null) {
				throw failure;
			}
		}

		public void close() {
			// Holds no resources
		}
	}
}
