package jp.cssj.server.socket.ctip.v2;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import jp.cssj.cti2.CTIDriver;
import jp.cssj.cti2.CTISession;
import jp.cssj.cti2.message.MessageHandler;
import jp.cssj.cti2.progress.ProgressListener;
import jp.cssj.cti2.results.NopResults;
import jp.cssj.cti2.results.Results;
import jp.cssj.driver.ctip.CTIPDriver;
import jp.cssj.server.socket.CTIServer;
import jp.cssj.server.socket.ProtocolHandler;
import net.zamasoft.zstream.resolver.Source;
import net.zamasoft.zstream.resolver.SourceMetadata;
import net.zamasoft.zstream.resolver.SourceResolver;
import net.zamasoft.zstream.resolver.util.SimpleSourceMetadata;

/**
 * An abort that arrives between conversions is passed to the session, and the connection goes on. The server read the
 * abort mode from the packet of the running conversion, which is not there between conversions, and dropped the
 * connection.
 */
class IdleAbortRoundTripTest {
	private Engine engine;
	private CTIServer server;
	private CTISession session;

	@BeforeEach
	void start() throws IOException {
		this.engine = new Engine();
		final int port = freePort();
		this.server = new CTIServer();
		final Properties props = new Properties();
		props.setProperty("jp.cssj.cssjd.port", String.valueOf(port));
		props.setProperty("jp.cssj.cssjd.maxThreads", "2");
		props.setProperty("jp.cssj.cssjd.timeout", "5");
		this.server.setConfigFile(new File("."), props);
		this.server.setProtocolHandlers(
				new ProtocolHandler[] { new V2ProtocolHandler(URI.create("ctip://fake/"), this.engine) });
		this.server.startup();
		this.session = new CTIPDriver().getSession(URI.create("ctip://127.0.0.1:" + port + "/"),
				new HashMap<String, String>());
	}

	@AfterEach
	void stop() throws IOException {
		try {
			this.session.close();
		} finally {
			this.server.shutdown();
		}
	}

	@Test
	void abortBetweenConversionsReachesTheSessionAndTheConnectionGoesOn() throws Exception {
		this.session.setResults(NopResults.SHARED_INSTANCE);
		try (OutputStream out = this.session.transcode(meta())) {
			out.write("first".getBytes("UTF-8"));
		}

		this.session.abort(CTISession.ABORT_FORCE);

		this.session.reset();
		this.session.setResults(NopResults.SHARED_INSTANCE);
		try (OutputStream out = this.session.transcode(meta())) {
			out.write("second".getBytes("UTF-8"));
		}
		assertEquals(2, this.engine.completed.get(), "the conversion after the abort did not complete");
		assertEquals(1, this.engine.connections.get(), "the connection did not go on");
		assertEquals(List.of(CTISession.ABORT_FORCE), this.engine.aborts);
	}

	private static SourceMetadata meta() {
		return new SimpleSourceMetadata(URI.create("."), "text/plain", "UTF-8", -1L);
	}

	private static int freePort() throws IOException {
		try (ServerSocket socket = new ServerSocket(0)) {
			socket.setReuseAddress(true);
			return socket.getLocalPort();
		}
	}

	/** A conversion engine that only reads the body, and records the aborts it is asked for. */
	private static final class Engine implements CTIDriver {
		final AtomicInteger completed = new AtomicInteger();
		final AtomicInteger connections = new AtomicInteger();
		final List<Byte> aborts = new CopyOnWriteArrayList<>();

		public boolean match(final URI uri) {
			return true;
		}

		public CTISession getSession(final URI uri, final Map<String, String> props) {
			this.connections.incrementAndGet();
			return new Session();
		}

		private final class Session implements CTISession {
			public void transcode(final Source source) throws IOException {
				try (InputStream in = source.getInputStream()) {
					in.readAllBytes();
				}
				Engine.this.completed.incrementAndGet();
			}

			public void abort(final byte mode) {
				Engine.this.aborts.add(mode);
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
}
