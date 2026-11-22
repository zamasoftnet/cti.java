package jp.cssj.server.socket;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.BindException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

import javax.net.ServerSocketFactory;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

import jp.cssj.server.acl.Acl;

/**
 * A server that listens on sockets.
 * 
 * @author MIYABE Tatsuhiko
 * @version $Id: CTIServer.java 1552 2018-04-26 01:43:24Z miyabe $
 */
public class CTIServer {
	private static final Logger LOG = Logger.getLogger(CTIServer.class.getName());

	private static final Logger ACCESS = Logger.getLogger("jp.cssj.copper.access");

	private static final long FORCED_SHUTDOWN_TIMEOUT_SECONDS = 5;

	/**
	 * Longest first line (the protocol identification) accepted, in bytes. The line is read before the client is
	 * authenticated, so it must not be buffered without a limit.
	 */
	static final int MAX_PROTOCOL_LINE_LENGTH = 1024;

	/** Pause between a failed accept and the next one, in milliseconds. */
	private static final long ACCEPT_RETRY_PAUSE = 200L;

	private ProtocolHandler[] handlers = null;

	/**
	 * Listening port, queue size, timeout, minimum worker count, and maximum worker count.
	 */
	private int port = -1, tlsPort = -1, backlog = 30, timeout = 180000, minThreads = 10, maxThreads = 50;

	private long shutdownTimeout = -1L;

	private File keyStore;

	private String keyPassword, keyStorePassword;

	private ServerSocket serverSocket;

	private ServerSocket tlsServerSocket;

	private Semaphore permits;

	private ExecutorService executor;

	private final Set<Socket> activeSockets = ConcurrentHashMap.newKeySet();

	private final AtomicInteger activeConnections = new AtomicInteger();

	private volatile boolean running = true;

	private volatile boolean forceClosing = false;

	private final AtomicLong accessCount = new AtomicLong();

	public CTIServer() {
		// nothing to do
	}

	public int getTotalThreads() {
		return this.maxThreads;
	}

	public int getFreeThreads() {
		Semaphore permits = this.permits;
		return permits == null ? this.maxThreads : permits.availablePermits();
	}

	public int getMaxThreads() {
		return this.maxThreads;
	}

	public long getAccessCount() {
		return this.accessCount.get();
	}

	public void setProtocolHandlers(ProtocolHandler[] handlers) {
		this.handlers = handlers;
	}

	public synchronized void setConfigFile(File configFile, Properties props) throws IOException {
		// Load settings
		LOG.fine("設定ファイルを読み込みます");
		if (props == null) {
			props = new Properties();
			try (InputStream in = new BufferedInputStream(new FileInputStream(configFile))) {
				props.load(in);
			}
		}
		this.port = Integer.parseInt(props.getProperty("jp.cssj.cssjd.port", String.valueOf(this.port)));
		this.backlog = Integer.parseInt(props.getProperty("jp.cssj.cssjd.backlog", String.valueOf(this.backlog)));
		this.timeout = Integer.parseInt(props.getProperty("jp.cssj.cssjd.timeout", String.valueOf(this.timeout / 1000)))
				* 1000;
		long shutdownTimeoutSeconds = Long.parseLong(
				props.getProperty("jp.cssj.cssjd.shutdownTimeout", String.valueOf(this.timeout / 1000)));
		this.shutdownTimeout = shutdownTimeoutSeconds < 0 ? -1L : shutdownTimeoutSeconds * 1000L;
		this.maxThreads = Integer
				.parseInt(props.getProperty("jp.cssj.cssjd.maxThreads", String.valueOf(this.maxThreads)));
		this.minThreads = Integer
				.parseInt(props.getProperty("jp.cssj.cssjd.minThreads", String.valueOf(this.minThreads)));
		this.maxThreads = Math.max(1, this.maxThreads);
		this.minThreads = Math.max(0, this.minThreads);

		this.tlsPort = Integer.parseInt(props.getProperty("jp.cssj.cssjd.tls.port", String.valueOf(this.tlsPort)));
		if (this.tlsPort != -1) {
			this.keyStore = new File(configFile.getParentFile(),
					props.getProperty("jp.cssj.cssjd.tls.keyStore", "keystore"));
			this.keyStorePassword = props.getProperty("jp.cssj.cssjd.tls.keyStorePassword", "");
			this.keyPassword = props.getProperty("jp.cssj.cssjd.tls.keyPassword", "");
		}
	}

	/** Accepts the next connection. Separate so that a test can make an accept fail. */
	Socket acceptConnection(ServerSocket serverSocket) throws IOException {
		return serverSocket.accept();
	}

	private void accept(ServerSocket serverSocket) {
		boolean failing = false;
		while (this.running && !serverSocket.isClosed()) {
			final Socket socket;
			try {
				socket = this.acceptConnection(serverSocket);
			} catch (IOException | RuntimeException e) {
				if (!this.running || serverSocket.isClosed()) {
					LOG.log(Level.FINE, "ソケットがクローズされました", e);
					break;
				}
				// A failed accept does not end the listener: the process can be out of file descriptors for a
				// moment, and the connections waiting in the backlog are served once accept works again. Only the
				// first failure in a row is a warning, so that a long shortage does not fill the log.
				LOG.log(failing ? Level.FINE : Level.WARNING, "接続を受け付けられませんでした。再試行します", e);
				failing = true;
				try {
					Thread.sleep(ACCEPT_RETRY_PAUSE);
				} catch (InterruptedException interrupted) {
					Thread.currentThread().interrupt();
					break;
				}
				continue;
			}
			failing = false;
			try {
				socket.setSoTimeout(this.timeout);
			} catch (IOException | RuntimeException e) {
				// The connection is gone already: the listener goes on to the next one
				LOG.log(Level.FINE, "接続のタイムアウトを設定できませんでした", e);
				this.closeSocket(socket);
				continue;
			}
			if (this.acquirePermit(socket)) {
				this.startConnection(socket);
			}
		}
	}

	private boolean acquirePermit(Socket socket) {
		try {
			while (this.running) {
				if (this.permits.tryAcquire(500, TimeUnit.MILLISECONDS)) {
					return true;
				}
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
		this.closeSocket(socket);
		return false;
	}

	private void startConnection(Socket socket) {
		try {
			this.activeSockets.add(socket);
			this.executor.execute(() -> this.process(socket));
		} catch (Throwable e) {
			this.activeSockets.remove(socket);
			this.permits.release();
			this.closeSocket(socket);
			if (this.running) {
				LOG.log(Level.WARNING, "接続処理を開始できません", e);
			}
			if (e instanceof Error error) {
				throw error;
			}
		}
	}

	private void process(Socket socket) {
		this.activeConnections.incrementAndGet();
		try {
			this.handle(socket);
		} finally {
			this.activeSockets.remove(socket);
			this.activeConnections.decrementAndGet();
			this.permits.release();
			this.closeSocket(socket);
		}
	}

	private void handle(Socket socket) {
		final InetAddress remoteAddress = socket.getInetAddress();
		final String remoteHost = remoteAddress.getHostAddress();
		try {
			Acl acl = Acl.find(remoteHost);
			if (acl == null || !acl.checkAccess(remoteAddress)) {
				ACCESS.info(remoteHost + "からのアクセスを拒否しました");
				return;
			}

			this.accessCount.incrementAndGet();
			final InputStream in = socket.getInputStream();
			final OutputStream out = socket.getOutputStream();

			StringBuilder buff = new StringBuilder();
			for (int b = in.read(); b != -1 && b != '\n'; b = in.read()) {
				if (buff.length() >= MAX_PROTOCOL_LINE_LENGTH) {
					throw new IOException("Protocol line too long");
				}
				buff.append((char) b);
			}
			String firstLine = buff.toString();

			ProtocolProcessor processor = null;
			for (ProtocolHandler handler : this.handlers) {
				if (handler.accepts(firstLine)) {
					processor = handler.newProcesor();
					break;
				}
			}
			if (processor == null) {
				throw new IOException("Unknown protocol:" + firstLine);
			}
			ACCESS.fine("Connected: " + remoteHost);
			try {
				processor.process(socket, in, out, firstLine);
			} finally {
				processor.close();
			}
		} catch (Throwable e) {
			if (this.forceClosing) {
				LOG.log(Level.FINE, "停止処理により接続処理を終了しました", e);
			} else {
				ACCESS.info(remoteHost + "から要求された処理を実行中にエラーが発生しました");
				LOG.log(Level.WARNING, "処理を実行中にエラーが発生しました", e);
			}
		}
	}

	private void closeSocket(Socket socket) {
		try {
			socket.close();
		} catch (Exception e) {
			// ignore
		}
	}

	private boolean awaitShutdown(ExecutorService executor) throws InterruptedException {
		if (this.shutdownTimeout < 0) {
			while (!executor.awaitTermination(1, TimeUnit.DAYS)) {
				// wait indefinitely, preserving the legacy graceful shutdown default when requested
			}
			return true;
		}
		return executor.awaitTermination(this.shutdownTimeout, TimeUnit.MILLISECONDS);
	}

	/**
	 * Starts the server.
	 * 
	 * @throws IOException
	 */
	public synchronized void startup() throws BindException, IOException {
		this.permits = new Semaphore(this.maxThreads);
		// Assign a virtual thread to each connection. Use permits to limit concurrency.
		this.executor = Executors.newThreadPerTaskExecutor(
				Thread.ofVirtual().name("CopperServer worker-", 0).factory());

		// Start the server
		if (this.port != -1) {
			this.serverSocket = new ServerSocket(this.port, this.backlog);
		}

		if (this.tlsPort != -1) {
			try {
				this.tlsServerSocket = this.createTlsServerSocket();
			} catch (IOException | RuntimeException e) {
				// The TLS listener was asked for: a server without it must not come up as if all were well. No
				// thread has been started yet; the plain listener opened above is given back.
				if (this.serverSocket != null) {
					try {
						this.serverSocket.close();
					} catch (IOException ignored) {
						// The failure of the TLS listener is the one to report
					}
					this.serverSocket = null;
				}
				throw e;
			}
		}

		if (this.serverSocket != null) {
			Thread.ofPlatform().daemon().name(CTIServer.class.getName() + "-plain").start(() -> {
				LOG.info("サーバーを" + port + "番ポートで起動します");
				CTIServer.this.accept(CTIServer.this.serverSocket);
			});
		}
		if (this.tlsServerSocket != null) {
			Thread.ofPlatform().daemon().name(CTIServer.class.getName() + "-tls").start(() -> {
				LOG.info("TLS サーバーを" + tlsPort + "番ポートで起動します");
				CTIServer.this.accept(CTIServer.this.tlsServerSocket);
			});
		}
	}

	/**
	 * Opens the TLS listener. The key store is opened with the key store password, and the key in it with the key
	 * password.
	 *
	 * @throws BindException if the port is in use
	 * @throws IOException   if the key store cannot be read, a password is wrong, or the listener cannot be opened
	 */
	private ServerSocket createTlsServerSocket() throws IOException {
		final SSLContext sslCtxt;
		try {
			KeyStore keyStore = KeyStore.getInstance("JKS");
			try (InputStream in = new FileInputStream(this.keyStore)) {
				keyStore.load(in, this.keyStorePassword.toCharArray());
			}
			KeyManagerFactory kmf = KeyManagerFactory.getInstance("SunX509");
			kmf.init(keyStore, this.keyPassword.toCharArray());
			sslCtxt = SSLContext.getInstance("TLS");
			sslCtxt.init(kmf.getKeyManagers(), null, null);
		} catch (IOException | GeneralSecurityException e) {
			throw new IOException("TLS の設定が不正です (" + this.keyStore + "): " + e.getMessage(), e);
		}
		ServerSocketFactory ssf = sslCtxt.getServerSocketFactory();
		return ssf.createServerSocket(this.tlsPort, this.backlog);
	}

	/**
	 * Stops the server.
	 *
	 */
	public synchronized void shutdown() {
		if (!this.running) {
			return;
		}
		this.running = false;
		this.forceClosing = false;
		if (this.serverSocket != null) {
			try {
				this.serverSocket.close();
			} catch (IOException e) {
				LOG.log(Level.WARNING, "待ち受けソケットをクローズできませんでした", e);
			}
		}
		if (this.tlsServerSocket != null) {
			try {
				this.tlsServerSocket.close();
			} catch (IOException e) {
				LOG.log(Level.WARNING, "SSL 待ち受けソケットをクローズできませんでした", e);
			}
		}
		LOG.info("サーバーを停止しています...");
		ExecutorService executor = this.executor;
		if (executor != null) {
			executor.shutdown();
			try {
				if (!this.awaitShutdown(executor)) {
					LOG.warning("接続処理の終了待ちがタイムアウトしました(実行中:" + this.activeConnections.get() + ")");
					this.forceClosing = true;
					for (Socket socket : this.activeSockets) {
						this.closeSocket(socket);
					}
					executor.shutdownNow();
					if (!executor.awaitTermination(FORCED_SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
						LOG.warning("強制停止後も接続処理が終了しません(実行中:" + this.activeConnections.get() + ")");
					}
				}
			} catch (InterruptedException e) {
				this.forceClosing = true;
				for (Socket socket : this.activeSockets) {
					this.closeSocket(socket);
				}
				executor.shutdownNow();
				Thread.currentThread().interrupt();
			}
		}
		LOG.info("サーバーを停止しました");
	}
}
