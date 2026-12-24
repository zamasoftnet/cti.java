package jp.cssj.server.socket.ctip.v2;

import java.io.BufferedReader;
import java.io.DataOutputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.Reader;
import java.net.Socket;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

import jp.cssj.cti2.CTIDriver;
import jp.cssj.cti2.CTISession;
import jp.cssj.cti2.TranscoderException;
import jp.cssj.cti2.helpers.CTIMessageCodes;
import jp.cssj.cti2.helpers.CTIMessageHelper;
import jp.cssj.cti2.message.MessageHandler;
import jp.cssj.cti2.progress.ProgressListener;
import jp.cssj.cti2.results.Results;
import jp.cssj.driver.ctip.common.ChannelIO;
import jp.cssj.driver.ctip.v2.V2ClientPackets;
import jp.cssj.driver.ctip.v2.V2ServerPackets;
import jp.cssj.driver.ctip.v2.V2Session;
import net.zamasoft.zstream.resolver.SourceMetadata;
import net.zamasoft.zstream.resolver.Source;
import net.zamasoft.zstream.resolver.cache.CachedSourceResolver;
import net.zamasoft.zstream.resolver.util.URIHelper;
import net.zamasoft.zstream.resolver.protocol.stream.StreamSource;
import net.zamasoft.zstream.io.FragmentedOutput;
import net.zamasoft.zstream.io.SequentialOutput;
import jp.cssj.server.ConversionGate;
import jp.cssj.server.socket.ProtocolProcessor;
import jp.cssj.server.socket.ctip.helpers.ResponseConsumer;
import jp.cssj.server.socket.ctip.helpers.ServerMessageHandler;

/**
 * @author MIYABE Tatsuhiko
 * @version $Id: V2ProtocolProcessor.java 1552 2018-04-26 01:43:24Z miyabe $
 */
public class V2ProtocolProcessor implements ResponseConsumer, ProtocolProcessor, SequentialOutput, Results, ProgressListener {
	private static final Logger LOG = Logger.getLogger(V2ProtocolHandler.class.getName());

	private final byte[] buff = new byte[V2Session.BUFFER_SIZE];

	private final URI uri;

	private final CTIDriver driver;

	private CTISession session;

	private InputStream in;

	private DataOutputStream out;

	private String charset;

	private int bufferLength = 0;

	private int cursorId = -1;

	private long srcLength = -1L, srcRead = -1L, prevSrcRead = -1L;

	private V2RequestProducer request = null;

	private ClientSourceResolver clientResolver = null;

	/**
	 * The resolver of a client-resource mode that has been switched off. It stays until the next reset or close, which
	 * deletes the files it cached, and is taken up again if the mode is switched back on.
	 */
	private ClientSourceResolver idleClientResolver = null;

	private final List<MessageFilter> messageFilters = new ArrayList<>();

	private static class MessageFilter {
		private final char[] pattern = new char[4];
		private final boolean include;

		MessageFilter(String pattern, boolean include) {
			pattern = pattern.toUpperCase();
			for (int i = 0; i < this.pattern.length; ++i) {
				this.pattern[i] = pattern.charAt(i);
			}
			this.include = include;
		}

		boolean match(String code) {
			for (int i = 0; i < this.pattern.length; ++i) {
				if (this.pattern[i] == '?') {
					continue;
				}
				if (this.pattern[i] == code.charAt(i)) {
					continue;
				}
				return false;
			}
			return true;
		}
	}

	private class ClientSourceResolver extends CachedSourceResolver {
		protected URI mainURI = null;

		public Source resolve(URI uri) throws IOException, FileNotFoundException {
			if (uri.equals(this.mainURI)) {
				return super.resolve(uri);
			}

			// Exclude the data: scheme
			if ("data".equalsIgnoreCase(uri.getScheme())) {
				return super.resolve(uri);
			}

			// Send a resource request packet
			V2ProtocolProcessor v2pp = V2ProtocolProcessor.this;
			byte[] uriBytes = ChannelIO.toBytes(uri.toString(), v2pp.charset);
			{
				int length = uriBytes.length;
				if (length > Short.MAX_VALUE) {
					length = Short.MAX_VALUE;
				}
				int payload = 1 + 2 + length;
				v2pp.out.writeInt(payload);
				v2pp.out.writeByte(V2ServerPackets.RESOURCE_REQUEST);
				v2pp.out.writeShort((short) length);
				v2pp.out.write(uriBytes, 0, length);
			}

			// Wait until the client sends the resource
			v2pp.request.next();
			byte type = v2pp.request.getType();
			if (type == V2ClientPackets.MISSING_RESOURCE) {
				throw new FileNotFoundException(uri.toString());
			}
			if (type != V2ClientPackets.START_RESOURCE) {
				throw new IllegalStateException(uri.toString());
			}

			String uriStr = v2pp.request.getURI();
			try {
				uri = URIHelper.create(charset, uriStr);
			} catch (URISyntaxException e) {
				short code = CTIMessageCodes.WARN_BAD_RESOURCE_URI;
				String[] args = new String[] { uriStr };
				message(code, args, CTIMessageHelper.toString(code, args));
				uri = URI.create(".");
			}
			String mimeType = v2pp.request.getMimeType();
			String encoding = v2pp.request.getEncoding();
			long length = v2pp.request.getLength();
			v2pp.request.next();
			InputStream in = new V2RequestProducerInputStream(v2pp.request);
			try (StreamSource source = new StreamSource(uri, in, mimeType, encoding, length)) {
				super.putSource(source);
			}
			return super.resolve(uri);
		}
	}

	public V2ProtocolProcessor(URI uri, CTIDriver driver) throws IOException {
		this.uri = uri;
		this.driver = driver;
	}

	/** Concurrent conversion limit (shared with REST; 2026-10-03). */
	private ConversionGate gate = ConversionGate.UNLIMITED;

	/** The permit held by this connection. In continuous mode, hold it until join, reset, or the connection ends. */
	private ConversionGate.Permit permit = null;

	private boolean continuous = false;

	public void setConversionGate(final ConversionGate gate) {
		this.gate = gate == null ? ConversionGate.UNLIMITED : gate;
	}

	/**
	 * Acquires a permit before starting conversion. If no capacity is available, returns an abort exception
	 * to report to the user (without waiting).
	 */
	private TranscoderException enterGate() {
		if (this.permit != null) {
			return null;
		}
		this.permit = this.gate.tryEnter();
		if (this.permit != null) {
			return null;
		}
		final short code = CTIMessageCodes.ERROR_BUSY;
		final String[] args = { String.valueOf(this.gate.limit()) };
		return new TranscoderException(TranscoderException.STATE_BROKEN, code, args,
				CTIMessageHelper.toString(code, args));
	}

	/** Releases the permit. */
	private void leaveGate() {
		if (this.permit != null) {
			this.permit.close();
			this.permit = null;
		}
	}

	/** Longest authentication line accepted, in characters. */
	static final int MAX_AUTH_LINE_LENGTH = 8192;

	/**
	 * Reads the authentication line. The client is not authenticated yet, so unlike
	 * {@link BufferedReader#readLine()} this gives up beyond {@link #MAX_AUTH_LINE_LENGTH} characters instead of
	 * buffering whatever is sent.
	 */
	private static String readAuthLine(final Reader reader) throws IOException {
		final StringBuilder line = new StringBuilder();
		for (int c = reader.read(); c != -1 && c != '\n' && c != '\r'; c = reader.read()) {
			if (line.length() >= MAX_AUTH_LINE_LENGTH) {
				throw new IOException("Authentication line too long");
			}
			line.append((char) c);
		}
		return line.toString();
	}

	public void process(Socket socket, InputStream in, OutputStream out, String firstLine) throws IOException {
		this.in = in;
		this.out = new DataOutputStream(out);
		this.charset = firstLine.substring(firstLine.indexOf(' ') + 1);
		V2RequestProducer request = new V2RequestProducer(this.charset, this.in);

		// Before authentication
		BufferedReader reader = new BufferedReader(new InputStreamReader(this.in, this.charset));
		String line = readAuthLine(reader);
		int colon = line.indexOf(':');
		if (colon == -1) {
			throw new IOException("不正なリクエスト");
		}
		Map<String, String> props = new HashMap<>();
		String method = line.substring(0, colon);

		if (method.equals("PLAIN")) {
			int lf = line.indexOf(' ', colon + 2);
			if (lf != -1) {
				props.put("user", line.substring(colon + 2, lf));
				props.put("password", line.substring(lf + 1));
			}
		} else if (method.equals("OPTIONS")) {
			String[] options = line.substring(colon + 2).split("&");
			for (int i = 0; i < options.length; ++i) {
				String[] pair = options[i].split("=");
				props.put(pair[0], pair.length <= 1 ? "" : pair[1]);
			}

		} else {
			throw new IOException("不正なリクエスト");
		}
		try {
			props.put("remote-addr", socket.getInetAddress().getHostAddress());
			this.session = this.driver.getSession(this.uri, props);
		} catch (SecurityException e) {
			this.out.write("NG \n".getBytes(this.charset));
			return;
		}
		this.out.write("OK \n".getBytes(this.charset));

		// After authentication
		try {
			MessageHandler messageHandler = new ServerMessageHandler(this);
			this.session.setMessageHandler(messageHandler);

			request.next();
			FOR: for (;;) {
				switch (request.getType()) {
				case V2ClientPackets.PROPERTY -> {
					// Receive a property
					String name = request.getName();
					if (name != null && name.length() > 0) {
						String value = request.getValue();
						this.session.property(name, value);
						if (name.charAt(0) == 'p') {
							if (name.equals("processing.include-message")) {
								this.messageFilters.add(new MessageFilter(value, true));
							} else if (name.equals("processing.exclude-message")) {
								this.messageFilters.add(new MessageFilter(value, false));
							}
						}
					}
					request.next();
				}

				case V2ClientPackets.START_MAIN -> {
					// Start pipeline conversion
					URI uri;
					String uriStr = request.getURI();
					try {
						uri = URIHelper.create(this.charset, uriStr);
					} catch (URISyntaxException e) {
						short code = CTIMessageCodes.WARN_BAD_BASE_URI;
						String[] args = new String[] { uriStr };
						message(code, args, CTIMessageHelper.toString(code, args));
						uri = URI.create(".");
					}
					String mimeType = request.getMimeType();
					String encoding = request.getEncoding();
					long length = request.getLength();
					request.next();
					V2RequestProducerInputStream min = new V2RequestProducerInputStream(request,
							mode -> this.session.abort(mode));
					Source source = new StreamSource(uri, min, mimeType, encoding, length);
					this.srcLength = this.srcRead = this.prevSrcRead = -1L;
					this.session.setProgressListener(this);
					this.session.setResults(this);
					try {
						// Concurrent conversion limit (2026-10-03). Even on rejection, use the path below
						// to drain the body before reporting the abort
						final TranscoderException busy = this.enterGate();
						if (busy != null) {
							throw busy;
						}
						if (this.clientResolver != null) {
							this.clientResolver.putSource(source);
							this.request = request;
							try {
								this.clientResolver.mainURI = uri;
								this.session.transcode(uri);
							} finally {
								this.request = null;
								this.clientResolver.mainURI = null;
							}
						} else {
							this.session.transcode(source);
						}
						this.next();
						// A conversion can also return normally before the end of the body (a page limit that
						// stops it without failing it), while a thread of the engine that read the body ahead is
						// still inside a read of it. drain() waits for that read and discards the rest of the body,
						// so that this thread and that one never read the connection together. If the next request
						// arrives without EOF, it is handled in the next iteration.
						if (!min.drain()) {
							continue FOR;
						}
					} catch (TranscoderException e) {
						// Abort mid-body: drain through the client's EOF before reporting (2026-09-28). Earlier reporting
						// made drivers expecting termination after EOF keep waiting (Python, PHP, Perl) or drop the
						// connection (Java). If the next request arrives without EOF, the client is not waiting for termination;
						// do not report the abort, and handle that packet in the next iteration.
						if (!min.drain()) {
							continue FOR;
						}
						this.abort(e);
					} finally {
						if (!this.continuous) {
							this.leaveGate();
						}
					}
					request.next();
				}

				case V2ClientPackets.SERVER_MAIN -> {
					// Convert server-side data
					URI uri;
					String uriStr = request.getURI();
					try {
						uri = URIHelper.create(this.charset, uriStr);
					} catch (URISyntaxException e) {
						short code = CTIMessageCodes.ERROR_BAD_DOCUMENT_URI;
						String[] args = new String[] { uriStr };
						String mes = CTIMessageHelper.toString(code, args);
						message(code, args, mes);
						throw new TranscoderException(code, args, mes);
					}
					if (LOG.isLoggable(Level.FINE)) {
						LOG.fine("'" + uri + "'を変換します");
					}
					this.srcLength = this.srcRead = this.prevSrcRead = -1L;
					this.session.setProgressListener(this);
					this.session.setResults(this);
					this.request = request;
					try {
						final TranscoderException busy = this.enterGate();
						if (busy != null) {
							throw busy;
						}
						this.session.transcode(uri);
						this.next();
					} catch (TranscoderException e) {
						// Abort
						this.abort(e);
					} finally {
						this.request = null;
						if (!this.continuous) {
							this.leaveGate();
						}
					}
					request.next();
				}

				case V2ClientPackets.CLIENT_RESOURCE -> {
					// One resolver per reset: replacing it, or dropping it, left the files it had cached behind.
					if (request.getMode() == 1) {
						if (this.clientResolver == null) {
							this.clientResolver = this.idleClientResolver != null ? this.idleClientResolver
									: new ClientSourceResolver();
							this.idleClientResolver = null;
						}
					} else if (this.clientResolver != null) {
						this.idleClientResolver = this.clientResolver;
						this.clientResolver = null;
					}
					this.session.setSourceResolver(this.clientResolver);
					request.next();
				}

				case V2ClientPackets.CONTINUOUS -> {
					this.continuous = request.getMode() == 1;
					this.session.setContinuous(this.continuous);
					request.next();
				}

				case V2ClientPackets.START_RESOURCE -> {
					URI uri;
					String uriStr = request.getURI();
					try {
						uri = URIHelper.create(this.charset, uriStr);
					} catch (URISyntaxException e) {
						short code = CTIMessageCodes.WARN_BAD_RESOURCE_URI;
						String[] args = new String[] { uriStr };
						message(code, args, CTIMessageHelper.toString(code, args));
						uri = URI.create(".");
					}
					String mimeType = request.getMimeType();
					String encoding = request.getEncoding();
					long length = request.getLength();
					request.next();
					InputStream rin = new V2RequestProducerInputStream(request,
							mode -> this.session.abort(mode));
					this.session.resource(new StreamSource(uri, rin, mimeType, encoding, length));
					request.next();
				}

				// Ignore DATA chunks: after processing is aborted, they carry the remaining data being sent.
				case V2ClientPackets.DATA, V2ClientPackets.MISSING_RESOURCE, V2ClientPackets.EOF ->
					request.next();

				case V2ClientPackets.ABORT -> {
					// The packet just read: the field is set only while a conversion or a join runs.
					this.session.abort((byte) (request.getMode() + 1));
					request.next();
				}

				case V2ClientPackets.JOIN -> {
					this.request = request;
					try {
						this.session.join();
					} catch (TranscoderException e) {
						// A join that fails (a document of the run failed inside its conversion, or the output cannot
						// be finished) is reported like a conversion that fails (2026-12-24: the exception left this
						// loop and the connection was dropped without an answer).
						this.abort(e);
					} finally {
						this.request = null;
						this.leaveGate();
					}
					request.next();
				}

				case V2ClientPackets.RESET -> {
					this.reset();
					this.session.reset();
					this.leaveGate();
					this.continuous = false;
					request.next();
				}

				case V2ClientPackets.CLOSE -> {
					this.reset();
					break FOR;
				}

				case V2ClientPackets.SERVER_INFO -> {
					URI uri;
					String uriStr = request.getURI();
					try {
						uri = URIHelper.create(this.charset, uriStr);
					} catch (URISyntaxException e) {
						uri = URI.create(".");
					}
					try (InputStream infoIn = this.session.getServerInfo(uri)) {
						byte[] ibuf = new byte[1024];
						for (int len = infoIn.read(ibuf); len != -1; len = infoIn.read(ibuf)) {
							byte[] buff = new String(ibuf, 0, len).getBytes(this.charset);
							this.data(buff, 0, buff.length);
						}
					}
					this.eof();
					request.next();
				}

				default -> throw new IOException("不正なリクエストです: " + Integer.toHexString(request.getType()));
				}
			}
		} finally {
			try {
				this.session.close();
			} finally {
				this.leaveGate();
			}
		}
	}

	public synchronized void finishFragment(int id) throws IOException {
		this.flush(this.cursorId);
		this.out.writeInt(1 + 4);
		this.out.writeByte(V2ServerPackets.CLOSE_BLOCK);
		this.out.writeInt(id);
		this.out.flush();
	}

	/**
	 * Notifies the client that conversion has been aborted.
	 */
	private synchronized void abort(TranscoderException e) throws IOException {
		switch (e.getState()) {
		case TranscoderException.STATE_BROKEN -> this.abort((byte) 1, e.getCode(), e.getArgs(), e.getMessage());
		case TranscoderException.STATE_READABLE -> {
			if (this.cursorId == -2) {
				// EOF is already a terminal packet and an older client stops reading at
				// that point. Do not leave an unreachable ABORT in the next response.
				return;
			}
			// ABORT(mode=0) itself terminates a readable result. Sending EOF first
			// makes the client return before consuming ABORT and leaves the protocol
			// stream out of sync for the next request.
			this.finish();
			this.abort((byte) 0, e.getCode(), e.getArgs(), e.getMessage());
		}
		default -> throw new IllegalStateException();
		}
	}

	protected synchronized void abort(byte mode, short code, String[] args, String message) throws IOException {
		message = stringLimit(message);
		byte[] messageBytes = ChannelIO.toBytes(message, this.charset);
		int payload = 1 + 1 + 2 + 2 + messageBytes.length;

		byte[][] argsBytes = null;
		if (args != null) {
			argsBytes = new byte[args.length][];
			for (int i = 0; i < args.length; ++i) {
				String arg = stringLimit(args[i]);
				argsBytes[i] = ChannelIO.toBytes(arg, this.charset);
				payload += 2 + argsBytes[i].length;
			}
		}

		this.out.writeInt(payload);
		this.out.writeByte(V2ServerPackets.ABORT);
		this.out.writeByte(mode);
		this.out.writeShort(code);
		this.out.writeShort((short) messageBytes.length);
		this.out.write(messageBytes);
		if (args != null) {
			for (int i = 0; i < args.length; ++i) {
				this.out.writeShort((short) argsBytes[i].length);
				this.out.write(argsBytes[i]);
			}
		}
	}

	protected synchronized void mainLength(long srcLength) throws IOException {
		this.out.writeInt(1 + 8);
		this.out.writeByte(V2ServerPackets.MAIN_LENGTH);
		this.out.writeLong(srcLength);
		this.out.flush();
	}

	protected synchronized void mainRead(long srcRead) throws IOException {
		this.out.writeInt(1 + 8);
		this.out.writeByte(V2ServerPackets.MAIN_READ);
		this.out.writeLong(srcRead);
		this.out.flush();
	}

	protected synchronized void eof() throws IOException {
		this.out.writeInt(1);
		this.out.writeByte(V2ServerPackets.EOF);
		this.out.flush();
		this.cursorId = -2;
	}

	protected synchronized void next() throws IOException {
		if (this.cursorId == -2) {
			return;
		}
		this.out.writeInt(1);
		this.out.writeByte(V2ServerPackets.NEXT);
		this.out.flush();
	}

	public void sourceLength(long sourceLength) {
		this.srcLength = sourceLength;
	}

	public void progress(long serverRead) {
		this.srcRead = serverRead;
	}

	public synchronized void finish() throws IOException {
		if (this.cursorId == -1) {
			this.flush();
		} else {
			this.flush(this.cursorId);
		}
	}

	public synchronized void end() throws IOException {
		this.eof();
	}

	public void dispose() {
		// ignore
	}

	public void close() {
		if (this.out != null) {
			try {
				this.out.close();
			} catch (Exception e) {
				// ignore
			}
			this.out = null;
		}
		if (this.in != null) {
			try {
				this.in.close();
			} catch (Exception e) {
				// ignore
			}
			this.in = null;
		}
		this.reset();
	}

	protected void reset() {
		this.bufferLength = 0;
		if (this.clientResolver != null) {
			this.clientResolver.dispose();
			this.clientResolver = null;
		}
		if (this.idleClientResolver != null) {
			this.idleClientResolver.dispose();
			this.idleClientResolver = null;
		}
		this.messageFilters.clear();
		this.cursorId = -1;
	}

	public synchronized void addFragment() throws IOException {
		this.out.writeInt(1);
		this.out.writeByte(V2ServerPackets.ADD_BLOCK);
	}

	public synchronized void insertFragmentBefore(int anchorId) throws IOException {
		this.out.writeInt(1 + 4);
		this.out.writeByte(V2ServerPackets.INSERT_BLOCK);
		this.out.writeInt(anchorId);
	}

	public synchronized void write(int id, byte[] b, int off, int len) throws IOException {
		if (this.srcLength != -1L) {
			this.mainLength(this.srcLength);
			this.srcLength = -1L;
		}
		if (this.srcRead != this.prevSrcRead) {
			this.mainRead(this.srcRead);
			this.prevSrcRead = this.srcRead;
		}

		for (int i = 0; i < len; ++i) {
			if (this.bufferLength >= this.buff.length || this.cursorId != id) {
				this.flush(id);
			}
			this.buff[this.bufferLength++] = b[i + off];
		}
	}

	public synchronized void write(byte[] b, int off, int len) throws IOException {
		assert this.cursorId == -1;
		if (this.srcLength != -1L) {
			this.mainLength(this.srcLength);
			this.srcLength = -1L;
		}
		if (this.srcRead != this.prevSrcRead) {
			this.mainRead(this.srcRead);
			this.prevSrcRead = this.srcRead;
		}

		for (int i = 0; i < len; ++i) {
			if (this.bufferLength >= this.buff.length) {
				this.flush();
			}
			this.buff[this.bufferLength++] = b[i + off];
		}
	}

	protected synchronized void data(byte[] b, int off, int len) throws IOException {
		int payload = 1 + len;
		this.out.writeInt(payload);
		this.out.writeByte(V2ServerPackets.DATA);
		this.out.write(b, off, len);
	}

	protected static String stringLimit(String str) {
		// Limit to 3000 characters
		if (str != null && str.length() > 3000) {
			str = str.substring(0, 3000 - 3) + "...";
		}
		return str;
	}

	public synchronized void message(short code, String[] args, String message) throws IOException {
		if (!this.messageFilters.isEmpty()) {
			String codeStr = Integer.toHexString(code).toUpperCase();
			if (codeStr.length() == 4) {
				for (MessageFilter filter : this.messageFilters) {
					if (filter.match(codeStr)) {
						if (filter.include) {
							break;
						}
						return;
					}
				}
			}
		}

		message = stringLimit(message);
		byte[] messageBytes = ChannelIO.toBytes(message, this.charset);
		int payload = 1 + 2 + 2 + messageBytes.length;

		byte[][] argsBytes = null;
		if (args != null) {
			argsBytes = new byte[args.length][];
			for (int i = 0; i < args.length; ++i) {
				String arg = stringLimit(args[i]);
				argsBytes[i] = ChannelIO.toBytes(arg, this.charset);
				payload += 2 + argsBytes[i].length;
			}
		}

		this.out.writeInt(payload);
		this.out.writeByte(V2ServerPackets.MESSAGE);
		this.out.writeShort(code);
		this.out.writeShort((short) messageBytes.length);
		this.out.write(messageBytes);
		if (args != null) {
			for (int i = 0; i < args.length; ++i) {
				this.out.writeShort((short) argsBytes[i].length);
				this.out.write(argsBytes[i]);
			}
		}
	}

	protected synchronized void flush(int newId) throws IOException {
		if (this.bufferLength > 0) {
			int payload = 1 + 4 + this.bufferLength;
			this.out.writeInt(payload);
			this.out.writeByte(V2ServerPackets.BLOCK_DATA);
			this.out.writeInt(this.cursorId);
			this.out.write(this.buff, 0, this.bufferLength);
			this.bufferLength = 0;
		}
		this.cursorId = newId;
	}

	protected synchronized void flush() throws IOException {
		if (this.bufferLength > 0) {
			int payload = 1 + this.bufferLength;
			this.out.writeInt(payload);
			this.out.writeByte(V2ServerPackets.DATA);
			this.out.write(this.buff, 0, this.bufferLength);
			this.bufferLength = 0;
		}
	}

	public PositionInfo getPositionInfo() {
		throw new UnsupportedOperationException();
	}

	public boolean supportsPositionInfo() {
		return false;
	}

	// Results methods

	public boolean hasNext() {
		return true;
	}

	public synchronized FragmentedOutput nextBuilder(SourceMetadata metaSource) throws IOException {
		this.cursorId = -1;
		URI uri = metaSource.getURI();
		String mimeType = metaSource.getMimeType();
		String encoding = metaSource.getEncoding();
		long length = metaSource.getLength();
		byte[] uriBytes = ChannelIO.toBytes(uri.toString(), this.charset);
		byte[] mimeTypeBytes = ChannelIO.toBytes(mimeType, this.charset);
		byte[] encodingBytes = ChannelIO.toBytes(encoding, this.charset);

		int payload = 1 + 2 + uriBytes.length + 2 + mimeTypeBytes.length + 2 + encodingBytes.length + 8;
		this.out.writeInt(payload);
		this.out.write(V2ServerPackets.START_DATA);
		this.out.writeShort((short) uriBytes.length);
		this.out.write(uriBytes);
		this.out.writeShort((short) mimeTypeBytes.length);
		this.out.write(mimeTypeBytes);
		this.out.writeShort((short) encodingBytes.length);
		this.out.write(encodingBytes);
		this.out.writeLong(length);
		return new ResultOutput();
	}

	/**
	 * Output for one result. FragmentedOutput.close() marks the end of result construction, so this separates it
	 * from V2ProtocolProcessor.close(), which closes the connection.
	 */
	private class ResultOutput implements SequentialOutput {
		private boolean closed = false;

		public void addFragment() throws IOException {
			V2ProtocolProcessor.this.addFragment();
		}

		public void insertFragmentBefore(int anchorId) throws IOException {
			V2ProtocolProcessor.this.insertFragmentBefore(anchorId);
		}

		public void write(int id, byte[] b, int off, int len) throws IOException {
			V2ProtocolProcessor.this.write(id, b, off, len);
		}

		public void write(byte[] b, int off, int len) throws IOException {
			V2ProtocolProcessor.this.write(b, off, len);
		}

		public void finishFragment(int id) throws IOException {
			V2ProtocolProcessor.this.finishFragment(id);
		}

		public boolean supportsPositionInfo() {
			return false;
		}

		public PositionInfo getPositionInfo() {
			throw new UnsupportedOperationException();
		}

		public void close() throws IOException {
			if (this.closed) {
				return;
			}
			this.closed = true;
			V2ProtocolProcessor.this.finish();
		}
	}
}
