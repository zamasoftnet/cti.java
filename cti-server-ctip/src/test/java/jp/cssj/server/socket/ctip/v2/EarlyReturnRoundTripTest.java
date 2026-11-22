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
 * A conversion that returns normally before the end of its body (a page limit that stops it without failing it).
 * The rest of the body, up to the client's EOF, belongs to that conversion and is discarded with it, as it already
 * was for a conversion that failed in the middle of its body. The connection thread went straight on to read the
 * next request instead, beside a thread of the engine that could still be reading the body ahead, and took what was
 * left of the body for requests: an abort sent with the rest of the body was applied to the session afterwards.
 */
class EarlyReturnRoundTripTest {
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
	void restOfTheBodyIsDiscardedAfterAnEarlyReturn() throws Exception {
		try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), this.port)) {
			socket.setSoTimeout(5000);
			final OutputStream out = socket.getOutputStream();
			final DataInputStream in = new DataInputStream(socket.getInputStream());
			out.write("CTIP/2.0 UTF-8\nPLAIN: user password\n".getBytes(StandardCharsets.UTF_8));
			out.flush();
			final byte[] ok = new byte[4];
			in.readFully(ok);
			assertEquals("OK \n", new String(ok, StandardCharsets.UTF_8));

			// The engine reads five bytes of the body and returns
			this.engine.readOnly = 5;
			out.write(startMain());
			out.write(data("first"));
			out.flush();
			assertEquals(V2ServerPackets.NEXT, readPacketType(in), "the first conversion did not end normally");

			// The rest of the body arrives only now, with an abort in it
			out.write(data("rest"));
			out.write(packet(V2ClientPackets.ABORT, new byte[] { 1 }));
			out.write(packet(V2ClientPackets.EOF, new byte[0]));

			this.engine.readOnly = -1;
			out.write(startMain());
			out.write(data("second"));
			out.write(packet(V2ClientPackets.EOF, new byte[0]));
			out.flush();
			assertEquals(V2ServerPackets.NEXT, readPacketType(in), "the second conversion did not end normally");

			out.write(packet(V2ClientPackets.CLOSE, new byte[0]));
			out.flush();
			assertEquals(-1, in.read(), "the server did not close the connection");
		}
		assertEquals(List.of("first", "second"), this.engine.bodies);
		assertEquals(List.of(), this.engine.aborts, "the abort in the discarded body was applied to the session");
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

	/**
	 * A conversion engine that reads {@link #readOnly} bytes of the body, or all of it if that is negative, and
	 * returns normally. Records what it read and the aborts it is asked for.
	 */
	private static final class Engine implements CTIDriver, CTISession {
		final List<String> bodies = new CopyOnWriteArrayList<>();
		final List<Byte> aborts = new CopyOnWriteArrayList<>();
		volatile int readOnly = -1;

		public boolean match(final URI uri) {
			return true;
		}

		public CTISession getSession(final URI uri, final Map<String, String> props) {
			return this;
		}

		public void transcode(final Source source) throws IOException {
			final InputStream in = source.getInputStream();
			final int count = this.readOnly;
			final byte[] read = count < 0 ? in.readAllBytes() : in.readNBytes(count);
			this.bodies.add(new String(read, StandardCharsets.UTF_8));
		}

		public void abort(final byte mode) {
			this.aborts.add(mode);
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

		public void join() {
			// Not used
		}

		public void close() {
			// Holds no resources
		}
	}
}
