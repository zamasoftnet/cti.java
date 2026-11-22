package jp.cssj.server.socket.ctip.v2;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;

import org.junit.jupiter.api.Test;

/**
 * The authentication line is read before the client is authenticated: a line beyond the limit ends the connection
 * instead of being buffered whole.
 */
class V2ProtocolProcessorAuthLineTest {
	@Test
	void overlongAuthenticationLineIsRefusedWithoutReadingAllOfIt() throws Exception {
		final V2ProtocolProcessor processor = new V2ProtocolProcessor(URI.create("ctip://localhost/"), null);
		final int sent = 4 * 1024 * 1024;
		final EndlessLine in = new EndlessLine(sent);

		assertThrows(IOException.class,
				() -> processor.process(null, in, new ByteArrayOutputStream(), "CTIP/2.0 UTF-8"));

		assertTrue(in.read < sent / 2, "the whole line was read before it was refused: " + in.read + " bytes");
	}

	/** A line of {@code length} bytes with no colon in it, then a line feed. Counts the bytes handed out. */
	private static final class EndlessLine extends InputStream {
		private final int length;
		int read = 0;

		EndlessLine(final int length) {
			this.length = length;
		}

		@Override
		public int read() {
			if (this.read > this.length) {
				return -1;
			}
			return this.read++ == this.length ? '\n' : 'x';
		}

		@Override
		public int read(final byte[] b, final int off, final int len) {
			if (len == 0) {
				return 0;
			}
			int count = 0;
			while (count < len) {
				final int c = this.read();
				if (c == -1) {
					break;
				}
				b[off + count++] = (byte) c;
			}
			return count == 0 ? -1 : count;
		}
	}
}
