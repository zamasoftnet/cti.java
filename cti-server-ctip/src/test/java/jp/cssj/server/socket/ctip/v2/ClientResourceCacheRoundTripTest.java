package jp.cssj.server.socket.ctip.v2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.FileNotFoundException;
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
import java.util.concurrent.TimeUnit;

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
 * The files that the server caches in client-resource mode (the main document, the resources the client sends) are
 * deleted when the connection ends, also after the mode was set again or switched off: the resolver that held them
 * was replaced or dropped then, and nothing deleted its files.
 */
class ClientResourceCacheRoundTripTest {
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
	void cachedFilesGoWhenTheModeWasSetAgain() throws Exception {
		this.convertInClientResourceMode();
		this.session.setSourceResolver(new NoResources());
		this.session.close();
		this.assertTheCachedFileIsDeleted();
	}

	@Test
	void cachedFilesGoWhenTheModeWasSwitchedOff() throws Exception {
		this.convertInClientResourceMode();
		this.session.setSourceResolver(null);
		this.session.close();
		this.assertTheCachedFileIsDeleted();
	}

	private void convertInClientResourceMode() throws IOException {
		this.session.setSourceResolver(new NoResources());
		this.session.setResults(NopResults.SHARED_INSTANCE);
		try (OutputStream out = this.session.transcode(
				new SimpleSourceMetadata(URI.create("copper-test:/a.html"), "text/html", "UTF-8", -1L))) {
			out.write("<p>A</p>".getBytes("UTF-8"));
		}
		assertEquals(1, this.engine.cached.size(), "the main document was not converted from the server's cache");
		assertTrue(this.engine.cached.get(0).isFile(), "the main document is not cached in a file");
	}

	private void assertTheCachedFileIsDeleted() throws InterruptedException {
		final File file = this.engine.cached.get(0);
		final long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		while (file.exists() && System.nanoTime() < until) {
			Thread.sleep(10);
		}
		assertFalse(file.exists(), "the cached main document was left behind: " + file);
	}

	private static int freePort() throws IOException {
		try (ServerSocket socket = new ServerSocket(0)) {
			socket.setReuseAddress(true);
			return socket.getLocalPort();
		}
	}

	/** The client has no resources to send. */
	private static final class NoResources implements SourceResolver {
		public Source resolve(final URI uri) throws IOException {
			throw new FileNotFoundException(uri.toString());
		}

		public void release(final Source source) {
			// Nothing was resolved
		}
	}

	/** A conversion engine that reads the main document through the resolver, and records the file behind it. */
	private static final class Engine implements CTIDriver {
		final List<File> cached = new CopyOnWriteArrayList<>();

		public boolean match(final URI uri) {
			return true;
		}

		public CTISession getSession(final URI uri, final Map<String, String> props) {
			return new Session();
		}

		private final class Session implements CTISession {
			private SourceResolver resolver;

			public void transcode(final URI uri) throws IOException {
				final Source source = this.resolver.resolve(uri);
				try {
					Engine.this.cached.add(source.getFile());
					try (InputStream in = source.getInputStream()) {
						in.readAllBytes();
					}
				} finally {
					this.resolver.release(source);
				}
			}

			public void setSourceResolver(final SourceResolver resolver) {
				this.resolver = resolver;
			}

			public void transcode(final Source source) {
				throw new UnsupportedOperationException();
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

			public OutputStream transcode(final SourceMetadata metaSource) {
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
