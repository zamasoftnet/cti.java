package jp.cssj.server.rest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import jp.cssj.server.ConversionGate;
import jp.cssj.server.rest.RestTestSupport.Engine;
import jp.cssj.server.rest.RestTestSupport.Part;
import jp.cssj.server.rest.RestTestSupport.Request;
import jp.cssj.server.rest.RestTestSupport.Response;

/**
 * A conversion leaves nothing behind for the next conversion of the session, or for another user of the machine, to
 * pick up: not its failure, not the temporary copy of its document, and no temporary file that others can read.
 */
class RestSessionLeftoversTest {

	/**
	 * The failure of one conversion is not reported for the next conversion of the session. It stayed in the session,
	 * and {@code /messages} reported every later conversion as interrupted from its first poll on.
	 */
	@Test
	void failureOfOneConversionIsNotReportedForTheNext() throws Exception {
		final ConversionGate gate = new ConversionGate(1);
		final Engine engine = new Engine();
		engine.fail = true;
		final RestSession session = new RestSession(engine, true, false, 60000L, gate);
		assertTrue(session.transcode(Request.of("A").param("rest.async", "true").parsed(), new Response().response));
		RestTestSupport.await(() -> gate.running() == 0, "the first conversion did not end");
		assertTrue(messages(session).contains("<interrupted"), "the failed conversion was not reported");

		engine.fail = false;
		engine.hold = true;
		assertTrue(session.transcode(Request.of("B").param("rest.async", "true").parsed(), new Response().response));
		assertTrue(engine.entered.tryAcquire(5, TimeUnit.SECONDS), "the first conversion did not start");
		assertTrue(engine.entered.tryAcquire(5, TimeUnit.SECONDS), "the second conversion did not start");
		final String running = messages(session);
		assertFalse(running.contains("<interrupted"),
				"the failure of the first conversion was reported for the second: " + running);

		engine.release.release();
		RestTestSupport.await(() -> gate.running() == 0, "the second conversion did not end");
		assertFalse(messages(session).contains("<interrupted"));
		assertEquals(1, engine.completed.get());
		session.close();
	}

	/**
	 * A conversion that cannot start deletes the temporary copy of the main document it was handed. The copy was
	 * deleted only at the end of a conversion that did start.
	 */
	@Test
	void conversionThatCannotStartDeletesItsCopyOfTheDocument() throws Exception {
		final ConversionGate gate = new ConversionGate(1);
		final AtomicReference<RestSession> owner = new AtomicReference<>();
		final AtomicReference<File> copy = new AtomicReference<>();
		final Engine engine = new Engine() {
			@Override
			public void setContinuous(final boolean continuous) throws IOException {
				// The last step before the conversion starts: the task holds the copy of the document by now
				copy.set(mainDocumentCopy(owner.get()));
				throw new IOException("The engine session is gone");
			}
		};
		final RestSession session = new RestSession(engine, false, false, 60000L, gate);
		owner.set(session);

		assertThrows(IOException.class, () -> session.transcode(
				Request.multipart(new Part("rest.main", "doc.html", "<p>BODY</p>")).parsed(), new Response().response));

		assertNotNull(copy.get(), "the main document was not copied to a temporary file");
		assertFalse(copy.get().exists(), "the copy of the main document was left behind");
		assertEquals(0, gate.running());
		session.close();
	}

	/** The temporary files of a session can be read and written by their owner only, where files have an owner. */
	@Test
	void temporaryFilesAreForTheirOwnerOnly() throws Exception {
		assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"),
				"the file system has no owner permissions");
		final RestSession session = new RestSession(new Engine(), false, false, 60000L, ConversionGate.UNLIMITED);
		final File file = session.createSpoolFile();
		try {
			assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath())));
		} finally {
			file.delete();
			session.close();
		}
	}

	/** What {@code /messages} answers. */
	private static String messages(final RestSession session) throws Exception {
		final Response response = new Response();
		session.messages(Request.of("").path("/messages").parsed(), response.response);
		return response.body.toString();
	}

	/** The temporary file in which the task of a session holds the main document of the conversion being started. */
	private static File mainDocumentCopy(final RestSession session) {
		try {
			final Field task = RestSession.class.getDeclaredField("transcode");
			task.setAccessible(true);
			final Object transcode = task.get(session);
			final Field file = transcode.getClass().getDeclaredField("sourceFile");
			file.setAccessible(true);
			return (File) file.get(transcode);
		} catch (final ReflectiveOperationException e) {
			throw new AssertionError(e);
		}
	}
}
