package jp.cssj.server.socket.ctip.v2;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.util.Arrays;

import org.junit.jupiter.api.Test;

import jp.cssj.driver.ctip.v2.V2ClientPackets;
import jp.cssj.driver.ctip.v2.V2Session;

/**
 * The length of a DATA packet comes from the client. The protocol limits the data of one packet to the transfer buffer
 * of the drivers; a packet that claims another length is a protocol error. The server used to allocate a buffer of
 * whatever length the packet claimed, before any of its data had arrived: a five-byte header claimed hundreds of
 * megabytes, and a negative length failed with {@code NegativeArraySizeException}.
 */
class V2RequestProducerDataLengthTest {

	/** A packet that claims 768 MiB is refused from its header alone. */
	@Test
	void hugeDataLengthIsRefused() throws Exception {
		final V2RequestProducer producer = producer(header(0x30000001, V2ClientPackets.DATA));
		assertThrows(IOException.class, producer::next);
	}

	@Test
	void negativeDataLengthIsRefused() throws Exception {
		final V2RequestProducer producer = producer(header(-5, V2ClientPackets.DATA));
		assertThrows(IOException.class, producer::next);
	}

	/** The length counts the type byte: zero is not a packet. */
	@Test
	void zeroLengthIsRefused() throws Exception {
		final V2RequestProducer producer = producer(header(0, V2ClientPackets.DATA));
		assertThrows(IOException.class, producer::next);
	}

	/** One byte more than the transfer buffer is refused, even though the data is all there. */
	@Test
	void dataLongerThanTheTransferBufferIsRefused() throws Exception {
		final byte[] data = new byte[V2Session.BUFFER_SIZE + 1];
		final V2RequestProducer producer = producer(concat(dataPacket(data), header(1, V2ClientPackets.EOF)));
		assertThrows(IOException.class, producer::next);
		// The stream is out of step after the refused packet: nothing more is read from it
		assertThrows(IOException.class, producer::next);
	}

	/** A full transfer buffer, the most a driver sends, is read whole, and the packet after it is found. */
	@Test
	void fullTransferBufferIsRead() throws Exception {
		final byte[] data = new byte[V2Session.BUFFER_SIZE];
		for (int i = 0; i < data.length; ++i) {
			data[i] = (byte) i;
		}
		final V2RequestProducer producer = producer(concat(dataPacket(data), header(1, V2ClientPackets.EOF)));
		producer.next();
		assertEquals(V2ClientPackets.DATA, producer.getType());
		final byte[] read = new byte[data.length];
		assertEquals(data.length, producer.read(read, 0, read.length));
		assertArrayEquals(data, read);
		producer.next();
		assertEquals(V2ClientPackets.EOF, producer.getType());
	}

	/** A connection that ends inside a packet is the end of the input, not an index out of range. */
	@Test
	void connectionEndingInsideAPacketIsEndOfInput() throws Exception {
		final byte[] packet = dataPacket(new byte[100]);
		final V2RequestProducer producer = producer(Arrays.copyOf(packet, packet.length - 90));
		assertThrows(EOFException.class, producer::next);
	}

	private static V2RequestProducer producer(final byte[] bytes) {
		return new V2RequestProducer("UTF-8", new ByteArrayInputStream(bytes));
	}

	/** The five bytes that start a packet: the length, which counts the type byte, and the type. */
	private static byte[] header(final int length, final byte type) throws IOException {
		final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		final DataOutputStream out = new DataOutputStream(bytes);
		out.writeInt(length);
		out.writeByte(type);
		out.flush();
		return bytes.toByteArray();
	}

	private static byte[] dataPacket(final byte[] data) throws IOException {
		return concat(header(1 + data.length, V2ClientPackets.DATA), data);
	}

	private static byte[] concat(final byte[] a, final byte[] b) {
		final byte[] all = Arrays.copyOf(a, a.length + b.length);
		System.arraycopy(b, 0, all, a.length, b.length);
		return all;
	}
}
