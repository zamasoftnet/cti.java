package jp.cssj.server.rest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.Map;
import java.util.Set;

import javax.servlet.ServletConfig;
import javax.servlet.http.HttpServletResponse;

import org.junit.jupiter.api.Test;

import jp.cssj.server.rest.RestTestSupport.Driver;
import jp.cssj.server.rest.RestTestSupport.Request;
import jp.cssj.server.rest.RestTestSupport.Response;

/**
 * A servlet in direct mode converts for whoever connects, without authentication, and reads local files. It serves
 * only requests addressed to this machine by a loopback name, or by a name the operator has listed, and no request
 * that a page of another host makes. It used to look at the peer address alone: a web page whose host name had been
 * pointed at 127.0.0.1 was of the same origin as the servlet, and could have the user's local files converted and
 * read the result.
 */
class RestDirectModeTest {
	private static final Set<String> NONE = Collections.emptySet();

	@Test
	void requestsAddressedToALoopbackNameAreServed() {
		assertTrue(RestServlet.isDirectRequestAllowed("localhost", null, NONE));
		assertTrue(RestServlet.isDirectRequestAllowed("localhost:8803", null, NONE));
		assertTrue(RestServlet.isDirectRequestAllowed("LocalHost:8803", null, NONE));
		assertTrue(RestServlet.isDirectRequestAllowed("127.0.0.1:8803", null, NONE));
		assertTrue(RestServlet.isDirectRequestAllowed("127.8.9.10", null, NONE));
		assertTrue(RestServlet.isDirectRequestAllowed("[::1]:8803", null, NONE));
	}

	@Test
	void requestsAddressedToAnotherNameAreRefused() {
		// What a page sends after its host name has been pointed at this machine
		assertFalse(RestServlet.isDirectRequestAllowed("attacker.example:8803", null, NONE));
		assertFalse(RestServlet.isDirectRequestAllowed("localhost.attacker.example", null, NONE));
		assertFalse(RestServlet.isDirectRequestAllowed("127.0.0.1.attacker.example", null, NONE));
		assertFalse(RestServlet.isDirectRequestAllowed("attacker.example@localhost", null, NONE));
		assertFalse(RestServlet.isDirectRequestAllowed("192.168.0.10:8803", null, NONE));
		assertFalse(RestServlet.isDirectRequestAllowed("127.0.0.256", null, NONE));
		assertFalse(RestServlet.isDirectRequestAllowed("localhost:8803/path", null, NONE));
		assertFalse(RestServlet.isDirectRequestAllowed("", null, NONE));
		assertFalse(RestServlet.isDirectRequestAllowed(null, null, NONE));
	}

	@Test
	void namesTheOperatorListedAreServed() {
		final Set<String> listed = Set.of("print.example", "192.168.0.10");
		assertTrue(RestServlet.isDirectRequestAllowed("print.example:8803", null, listed));
		assertTrue(RestServlet.isDirectRequestAllowed("Print.Example", null, listed));
		assertTrue(RestServlet.isDirectRequestAllowed("192.168.0.10:8803", null, listed));
		assertTrue(RestServlet.isDirectRequestAllowed("localhost:8803", null, listed));
		assertFalse(RestServlet.isDirectRequestAllowed("other.example:8803", null, listed));
	}

	@Test
	void requestsMadeByAPageOfAnotherHostAreRefused() {
		assertTrue(RestServlet.isDirectRequestAllowed("localhost:8803", "http://localhost:8803", NONE));
		assertTrue(RestServlet.isDirectRequestAllowed("127.0.0.1:8803", "http://127.0.0.1:8803", NONE));
		assertTrue(RestServlet.isDirectRequestAllowed("[::1]:8803", "http://[::1]:8803", NONE));
		assertFalse(RestServlet.isDirectRequestAllowed("localhost:8803", "http://attacker.example", NONE));
		assertFalse(RestServlet.isDirectRequestAllowed("127.0.0.1:8803", "http://localhost:8803", NONE));
		// A page loaded from a file, or in a sandbox
		assertFalse(RestServlet.isDirectRequestAllowed("localhost:8803", "null", NONE));
	}

	/** The servlet applies the rule in direct mode, before it converts anything. */
	@Test
	void directServletConvertsOnlyForRequestsAddressedToThisMachine() throws Exception {
		final Driver driver = new Driver();
		final RestServlet servlet = new RestServlet();
		servlet.setDriver(driver);
		servlet.init(config(Map.of("direct", "1", RestServlet.DIRECT_HOSTS_PARAM, "print.example")));
		try {
			final Response refused = new Response();
			servlet.service(Request.of("<p>A</p>").header("Host", "attacker.example:8803").build(), refused.response);
			assertEquals(HttpServletResponse.SC_FORBIDDEN, refused.status);
			assertEquals(0, driver.sessions.size(), "a request addressed to another host was converted");

			final Response crossOrigin = new Response();
			servlet.service(Request.of("<p>A</p>").header("Host", "127.0.0.1:8803")
					.header("Origin", "http://attacker.example").build(), crossOrigin.response);
			assertEquals(HttpServletResponse.SC_FORBIDDEN, crossOrigin.status);
			assertEquals(0, driver.sessions.size(), "a request made by a page of another host was converted");

			final Response local = new Response();
			servlet.service(Request.of("<p>A</p>").header("Host", "127.0.0.1:8803").build(), local.response);
			assertEquals(HttpServletResponse.SC_OK, local.status);
			assertEquals(1, driver.sessions.size());
			assertEquals(1, driver.sessions.get(0).completed.get(), "the local request was not converted");

			final Response listed = new Response();
			servlet.service(Request.of("<p>A</p>").header("Host", "print.example:8803").build(), listed.response);
			assertEquals(HttpServletResponse.SC_OK, listed.status);
			assertEquals(2, driver.sessions.size(), "the request to a listed name was not converted");
		} finally {
			servlet.destroy();
		}
	}

	/** Outside direct mode clients authenticate, and are addressed by whatever name the server has. */
	@Test
	void authenticatingServletDoesNotLookAtTheHost() throws Exception {
		final Driver driver = new Driver();
		final RestServlet servlet = new RestServlet();
		servlet.setDriver(driver);
		servlet.init(config(Map.of()));
		try {
			final Response response = new Response();
			servlet.service(Request.of("<p>A</p>").header("Host", "convert.example:8097").build(), response.response);
			assertEquals(HttpServletResponse.SC_OK, response.status);
			assertEquals(1, driver.sessions.size());
		} finally {
			servlet.destroy();
		}
	}

	private static ServletConfig config(final Map<String, String> parameters) {
		return (ServletConfig) Proxy.newProxyInstance(RestDirectModeTest.class.getClassLoader(),
				new Class<?>[] { ServletConfig.class }, (proxy, method, args) -> {
					switch (method.getName()) {
					case "getInitParameter":
						return parameters.get(args[0]);
					case "getInitParameterNames":
						return Collections.enumeration(parameters.keySet());
					case "getServletName":
						return "rest";
					case "toString":
						return "MockServletConfig";
					case "hashCode":
						return System.identityHashCode(proxy);
					case "equals":
						return proxy == args[0];
					default:
						return null;
					}
				});
	}
}
