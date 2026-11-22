package jp.cssj.server.socket;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Properties;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The TLS listener of the server. The key store is opened with the key store password and the key in it with the key
 * password; the two were passed the other way round, so that a store whose passwords differ could not be used. And a
 * TLS listener that was asked for and cannot be opened fails the start: the server used to log a warning and come up
 * with the plain listener alone.
 */
class CTIServerTlsTest {
	private static final String STORE_PASSWORD = "store-password";

	private static final String KEY_PASSWORD = "key-password";

	@TempDir
	File dir;

	@Test
	void tlsListenerOpensWhenTheStoreAndTheKeyHaveDifferentPasswords() throws Exception {
		writeKeyStore(new File(this.dir, "keystore"));
		final int port = freePort();
		final CTIServer server = this.server(-1, port, STORE_PASSWORD, KEY_PASSWORD);
		server.startup();
		try (SSLSocket socket = (SSLSocket) trustingClient().getSocketFactory()
				.createSocket(InetAddress.getLoopbackAddress(), port)) {
			socket.setSoTimeout(5000);
			socket.startHandshake();
			final OutputStream out = socket.getOutputStream();
			out.write("TEST\n".getBytes(StandardCharsets.US_ASCII));
			out.flush();
			final BufferedReader reader = new BufferedReader(
					new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
			assertEquals("hello", reader.readLine());
		} finally {
			server.shutdown();
		}
	}

	@Test
	void startFailsWhenTheConfiguredTlsListenerCannotBeOpened() throws Exception {
		writeKeyStore(new File(this.dir, "keystore"));
		final int plainPort = freePort();
		final CTIServer server = this.server(plainPort, freePort(), STORE_PASSWORD, "not-the-key-password");
		try {
			assertThrows(IOException.class, server::startup);
			// The plain listener, opened before the TLS one, is not left behind: the port can be bound again
			new ServerSocket(plainPort).close();
		} finally {
			server.shutdown();
		}
	}

	private CTIServer server(final int port, final int tlsPort, final String keyStorePassword,
			final String keyPassword) throws IOException {
		final CTIServer server = new CTIServer();
		final Properties props = new Properties();
		if (port != -1) {
			props.setProperty("jp.cssj.cssjd.port", String.valueOf(port));
		}
		props.setProperty("jp.cssj.cssjd.tls.port", String.valueOf(tlsPort));
		props.setProperty("jp.cssj.cssjd.tls.keyStorePassword", keyStorePassword);
		props.setProperty("jp.cssj.cssjd.tls.keyPassword", keyPassword);
		props.setProperty("jp.cssj.cssjd.maxThreads", "1");
		props.setProperty("jp.cssj.cssjd.timeout", "5");
		// The key store is looked up beside the configuration file, under its default name
		server.setConfigFile(new File(this.dir, "copperd.properties"), props);
		server.setProtocolHandlers(new ProtocolHandler[] { new GreetingProtocolHandler() });
		return server;
	}

	private static int freePort() throws IOException {
		try (ServerSocket socket = new ServerSocket(0)) {
			socket.setReuseAddress(true);
			return socket.getLocalPort();
		}
	}

	/** A client that accepts any server certificate: the test is about the listener, not about trust. */
	private static SSLContext trustingClient() throws Exception {
		final SSLContext context = SSLContext.getInstance("TLS");
		context.init(null, new TrustManager[] { new X509TrustManager() {
			public void checkClientTrusted(final X509Certificate[] chain, final String authType) {
				// Unused
			}

			public void checkServerTrusted(final X509Certificate[] chain, final String authType) {
				// Any certificate
			}

			public X509Certificate[] getAcceptedIssuers() {
				return new X509Certificate[0];
			}
		} }, null);
		return context;
	}

	/**
	 * Writes a JKS key store with one RSA key and its self-signed certificate. The store is protected with
	 * {@link #STORE_PASSWORD} and the key with {@link #KEY_PASSWORD}.
	 */
	private static void writeKeyStore(final File file) throws Exception {
		final KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
		generator.initialize(2048);
		final KeyPair pair = generator.generateKeyPair();
		final KeyStore store = KeyStore.getInstance("JKS");
		store.load(null, null);
		store.setKeyEntry("server", pair.getPrivate(), KEY_PASSWORD.toCharArray(),
				new Certificate[] { selfSigned(pair) });
		try (OutputStream out = new FileOutputStream(file)) {
			store.store(out, STORE_PASSWORD.toCharArray());
		}
	}

	/**
	 * Makes a self-signed X.509 certificate for a key pair. The JDK has no public API that issues certificates, so
	 * the few DER structures of a minimal one are written out here.
	 */
	private static Certificate selfSigned(final KeyPair pair) throws Exception {
		// AlgorithmIdentifier: sha256WithRSAEncryption (1.2.840.113549.1.1.11) with NULL parameters
		final byte[] algorithm = der(0x30, new byte[] { 0x06, 0x09, 0x2A, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xF7,
				0x0D, 0x01, 0x01, 0x0B, 0x05, 0x00 });
		// Name: one RelativeDistinguishedName, commonName (2.5.4.3) = localhost
		final byte[] name = der(0x30, der(0x31, der(0x30, concat(new byte[] { 0x06, 0x03, 0x55, 0x04, 0x03 },
				der(0x0C, "localhost".getBytes(StandardCharsets.US_ASCII))))));
		// Validity: two UTCTime values, 2020-01-01 to 2049-12-31
		final byte[] validity = der(0x30, concat(der(0x17, "200101000000Z".getBytes(StandardCharsets.US_ASCII)),
				der(0x17, "491231235959Z".getBytes(StandardCharsets.US_ASCII))));
		// TBSCertificate: version v3, serial number 1, signature algorithm, issuer, validity, subject, public key
		final byte[] tbs = der(0x30, concat(new byte[] { (byte) 0xA0, 0x03, 0x02, 0x01, 0x02 },
				new byte[] { 0x02, 0x01, 0x01 }, algorithm, name, validity, name, pair.getPublic().getEncoded()));
		final Signature signer = Signature.getInstance("SHA256withRSA");
		signer.initSign(pair.getPrivate());
		signer.update(tbs);
		final byte[] signature = signer.sign();
		// BIT STRING: a first byte that counts the unused bits (none), then the signature
		final byte[] bits = new byte[1 + signature.length];
		System.arraycopy(signature, 0, bits, 1, signature.length);
		final byte[] certificate = der(0x30, concat(tbs, algorithm, der(0x03, bits)));
		return CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(certificate));
	}

	/** One DER element: the tag, the length, the content. */
	private static byte[] der(final int tag, final byte[] content) {
		final ByteArrayOutputStream out = new ByteArrayOutputStream();
		out.write(tag);
		if (content.length < 0x80) {
			out.write(content.length);
		} else if (content.length < 0x100) {
			out.write(0x81);
			out.write(content.length);
		} else {
			out.write(0x82);
			out.write(content.length >> 8);
			out.write(content.length);
		}
		out.write(content, 0, content.length);
		return out.toByteArray();
	}

	private static byte[] concat(final byte[]... parts) {
		final ByteArrayOutputStream out = new ByteArrayOutputStream();
		for (final byte[] part : parts) {
			out.write(part, 0, part.length);
		}
		return out.toByteArray();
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
