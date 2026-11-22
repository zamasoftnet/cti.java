package jp.cssj.server.rest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import jp.cssj.server.ConversionGate;
import jp.cssj.server.rest.RestTestSupport.Driver;
import jp.cssj.server.rest.RestTestSupport.Engine;
import jp.cssj.server.rest.RestTestSupport.Request;
import jp.cssj.server.rest.RestTestSupport.Response;

/**
 * How a session ends while its conversion runs: closed by the client, reset, replaced, or expired. The conversion is
 * aborted first, the session waits a bounded time for it, and the engine session is closed or reset only once the
 * conversion has ended. A close used to wait for the conversion without aborting it, however long it took, and a
 * reset during a synchronous conversion reset the engine session under it.
 */
class RestSessionEndTest {

	/** Closing a session aborts its conversion, and closes the engine session after the conversion has ended. */
	@Test
	void closeAbortsTheConversionAndThenClosesTheEngineSession() throws Exception {
		final ConversionGate gate = new ConversionGate(1);
		final Engine engine = new Engine();
		engine.hold = true;
		engine.stopOnAbort = true;
		final RestSession session = new RestSession(engine, false, false, 60000L, gate);
		assertTrue(session.transcode(Request.of("A").param("rest.async", "true").parsed(), new Response().response));
		assertTrue(engine.entered.tryAcquire(5, TimeUnit.SECONDS), "the conversion did not start");

		assertTimeoutPreemptively(Duration.ofSeconds(8), () -> session.close());

		assertEquals(List.of("abort", "end", "close"), engine.events);
		assertEquals(0, gate.running(), "the closed session kept its permit");
	}

	/**
	 * A conversion that does not stop when it is aborted does not hold up the close, and the engine session is not
	 * closed under it: the conversion disposes of the session when it ends.
	 */
	@Test
	void closeLeavesAConversionThatDoesNotStopToDisposeOfTheSession() throws Exception {
		final ConversionGate gate = new ConversionGate(1);
		final Engine engine = new Engine();
		engine.hold = true;
		final RestSession session = new RestSession(engine, false, false, 60000L, gate);
		assertTrue(session.transcode(Request.of("A").param("rest.async", "true").parsed(), new Response().response));
		assertTrue(engine.entered.tryAcquire(5, TimeUnit.SECONDS), "the conversion did not start");

		assertTimeoutPreemptively(Duration.ofSeconds(8), () -> session.close(100L));
		assertEquals(List.of("abort"), engine.events, "the engine session was touched under the running conversion");
		assertEquals(1, gate.running(), "the permit was returned while the conversion was still running");
		final ConversionRefusedException refused = assertThrows(ConversionRefusedException.class,
				() -> session.transcode(Request.of("B").parsed(), new Response().response));
		assertEquals(RestServlet.ERROR_NO_SESSION, refused.getCode());

		engine.release.release();
		RestTestSupport.await(() -> engine.closed.get() == 1, "the conversion did not dispose of the session");
		assertEquals(List.of("abort", "end", "close"), engine.events);
		RestTestSupport.await(() -> gate.running() == 0, "the permit was not returned");
	}

	/** A reset aborts the conversion that is running, a synchronous one too, and resets the engine session after it. */
	@Test
	void resetAbortsTheConversionAndThenResetsTheEngineSession() throws Exception {
		final ConversionGate gate = new ConversionGate(1);
		final Engine engine = new Engine();
		engine.hold = true;
		engine.stopOnAbort = true;
		final RestSession session = new RestSession(engine, false, false, 60000L, gate);
		final Thread request = this.convertSynchronously(session, new AtomicReference<>());
		assertTrue(engine.entered.tryAcquire(5, TimeUnit.SECONDS), "the conversion did not start");

		assertTimeoutPreemptively(Duration.ofSeconds(8), () -> session.reset());
		request.join(5000);

		assertEquals(List.of("abort", "end", "reset"), engine.events);
		assertEquals(0, gate.running());
		// The session goes on
		engine.hold = false;
		assertTrue(session.transcode(Request.of("B").parsed(), new Response().response));
		assertEquals(2, engine.completed.get());
		session.close();
	}

	/**
	 * While a synchronous conversion that does not stop is still running, a reset is refused, and so is the next
	 * conversion. The reset used to go through under the running conversion, and the next request started a second
	 * conversion on the same engine session.
	 */
	@Test
	void resetIsRefusedWhileTheConversionHasNotEnded() throws Exception {
		final ConversionGate gate = new ConversionGate(2);
		final Engine engine = new Engine();
		engine.hold = true;
		final RestSession session = new RestSession(engine, false, false, 60000L, gate);
		final AtomicReference<Throwable> failure = new AtomicReference<>();
		final Thread request = this.convertSynchronously(session, failure);
		assertTrue(engine.entered.tryAcquire(5, TimeUnit.SECONDS), "the conversion did not start");

		final ConversionRefusedException reset = assertThrows(ConversionRefusedException.class,
				() -> session.reset(100L));
		assertEquals(RestServlet.ERROR_SESSION_BUSY, reset.getCode());
		final ConversionRefusedException next = assertThrows(ConversionRefusedException.class,
				() -> session.transcode(Request.of("B").parsed(), new Response().response));
		assertEquals(RestServlet.ERROR_SESSION_BUSY, next.getCode());
		assertEquals(0, engine.resets.get(), "the engine session was reset under the running conversion");

		engine.release.release();
		request.join(5000);
		assertNull(failure.get(), "the conversion failed");
		assertEquals(1, engine.mostRunning.get(), "two conversions ran on the one engine session");
		assertEquals(1, engine.completed.get());
		session.close();
	}

	/**
	 * A session with a conversion that does not stop does not keep the other sessions from expiring. The thread that
	 * expires idle sessions waited for the conversion of the first such session, and expired no other session
	 * meanwhile.
	 */
	@Test
	void expiryDoesNotWaitForARunningConversion() throws Exception {
		final Engine busy = new Engine();
		busy.hold = true;
		final Engine idle = new Engine();
		final RestServlet servlet = new RestServlet();
		servlet.setDriver(new Driver().prepare(busy).prepare(idle));
		final Request open = Request.of("").path("/open");
		// Sessions that expire a millisecond after their last access
		servlet.startSession(open.build(), "busy", new RestRequest(open.build()), 1L);
		servlet.startSession(open.build(), "idle", new RestRequest(open.build()), 1L);
		assertTrue(servlet.loadSession("busy").transcode(Request.of("A").param("rest.async", "true").parsed(),
				new Response().response));
		assertTrue(busy.entered.tryAcquire(5, TimeUnit.SECONDS), "the conversion did not start");
		Thread.sleep(50);

		assertTimeoutPreemptively(Duration.ofSeconds(8), () -> servlet.clean());

		assertNull(servlet.loadSession("busy"));
		assertNull(servlet.loadSession("idle"));
		assertEquals(List.of("close"), idle.events, "the idle session was not closed");
		assertEquals(List.of("abort"), busy.events, "the abandoned conversion was not aborted, or not left to end");

		busy.release.release();
		RestTestSupport.await(() -> busy.closed.get() == 1, "the conversion did not dispose of its session");
	}

	/** A session is not idle while a request waits for its synchronous conversion, however long that takes. */
	@Test
	void sessionDoesNotExpireUnderItsSynchronousConversion() throws Exception {
		final Engine engine = new Engine();
		engine.hold = true;
		final RestServlet servlet = new RestServlet();
		servlet.setDriver(new Driver().prepare(engine));
		final Request open = Request.of("").path("/open");
		servlet.startSession(open.build(), "one", new RestRequest(open.build()), 1L);
		final RestSession session = servlet.loadSession("one");
		final AtomicReference<Throwable> failure = new AtomicReference<>();
		final Thread request = this.convertSynchronously(session, failure);
		assertTrue(engine.entered.tryAcquire(5, TimeUnit.SECONDS), "the conversion did not start");
		Thread.sleep(50);

		servlet.clean();

		assertEquals(session, servlet.loadSession("one"), "the session expired under its conversion");
		assertEquals(List.of(), engine.events, "the conversion was aborted");
		engine.release.release();
		request.join(5000);
		assertNull(failure.get(), "the conversion failed");
		assertEquals(1, engine.completed.get());
		session.close();
	}

	/**
	 * Opening a session again under the same HTTP session closes the session that was there. It used to be replaced
	 * in the servlet's map only, and could then be neither closed nor expired.
	 */
	@Test
	void openingAgainUnderTheSameHttpSessionClosesTheFirstSession() throws Exception {
		final Driver driver = new Driver();
		final RestServlet servlet = new RestServlet();
		servlet.setDriver(driver);
		final Request open = Request.of("").path("/open").param("rest.httpSession", "true").httpSession("http-1");

		servlet.service(open.build(), new Response().response);
		assertEquals(1, driver.sessions.size());
		assertEquals(0, driver.sessions.get(0).closed.get());

		servlet.service(open.build(), new Response().response);
		assertEquals(2, driver.sessions.size());
		assertEquals(1, driver.sessions.get(0).closed.get(), "the session that was replaced was left open");
		assertEquals(0, driver.sessions.get(1).closed.get(), "the new session was closed");
	}

	/** Starts a synchronous conversion, which a request thread runs itself, on a thread of its own. */
	private Thread convertSynchronously(final RestSession session, final AtomicReference<Throwable> failure)
			throws Exception {
		final Request request = Request.of("S");
		final javax.servlet.http.HttpServletRequest req = request.parsed();
		return Thread.ofPlatform().start(() -> {
			try {
				session.transcode(req, new Response().response);
			} catch (final Throwable e) {
				failure.set(e);
			}
		});
	}
}
