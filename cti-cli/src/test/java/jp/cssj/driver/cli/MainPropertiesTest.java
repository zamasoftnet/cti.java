package jp.cssj.driver.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.Properties;

import org.apache.commons.cli.CommandLine;
import org.apache.commons.cli.DefaultParser;
import org.apache.commons.cli.ParseException;
import org.junit.jupiter.api.Test;

/**
 * {@code -p name=value} is cut at the first {@code '='} only.
 *
 * <p>
 * The option used to have {@code '='} as its value separator, so the command line parser cut a value at every
 * {@code '='}: {@code -p output.pdf.watermark.uri=data:image/png;base64,AAA=} became three values (an odd count,
 * reported as an error), and {@code -p a=http://host/x?y=1&z=2} four (an even count, silently read as the two
 * properties {@code a} and {@code 1&z}).
 * </p>
 */
class MainPropertiesTest {
	private static CommandLine parse(final String... args) throws ParseException {
		return new DefaultParser().parse(Main.OPTIONS, args);
	}

	/** The properties of a command line whose {@code -p} values are all complete. */
	private static Properties properties(final String... args) throws ParseException {
		final Properties props = new Properties();
		assertNull(Main.readProperties(parse(args).getOptionValues("p"), props), "a name without a value");
		return props;
	}

	@Test
	void aValueEndingWithEqualsIsKept() throws Exception {
		final Properties props = properties("-p", "output.pdf.watermark.uri=data:image/png;base64,AAA=");
		assertEquals("data:image/png;base64,AAA=", props.getProperty("output.pdf.watermark.uri"));
		assertEquals(1, props.size());
	}

	@Test
	void aValueWithAQueryStringIsOneProperty() throws Exception {
		final Properties props = properties("-p", "a=http://host/x?y=1&z=2");
		assertEquals("http://host/x?y=1&z=2", props.getProperty("a"));
		assertEquals(1, props.size());
	}

	@Test
	void severalValuesAfterOneOptionAndARepeatedOption() throws Exception {
		final String[] args = { "-in", "in.html", "-p", "a=1", "b=x=y", "-p", "c=3", "-out", "out.pdf" };
		final Properties props = properties(args);
		assertEquals("1", props.getProperty("a"));
		assertEquals("x=y", props.getProperty("b"));
		assertEquals("3", props.getProperty("c"));
		assertEquals(3, props.size());
		// The options around -p are still options
		final CommandLine line = parse(args);
		assertEquals("in.html", line.getOptionValue("in"));
		assertEquals("out.pdf", line.getOptionValue("out"));
	}

	@Test
	void theAttachedFormKeepsTheEqualsSignsOfItsValue() throws Exception {
		final Properties props = properties("-pa=b=c", "-p", "d=");
		assertEquals("b=c", props.getProperty("a"));
		assertEquals("", props.getProperty("d"));
		assertEquals(2, props.size());
	}

	@Test
	void aNameWithoutAValueIsReported() throws Exception {
		final Properties props = new Properties();
		assertEquals("b", Main.readProperties(parse("-p", "a=1", "b").getOptionValues("p"), props));
		assertEquals("1", props.getProperty("a"));
	}
}
