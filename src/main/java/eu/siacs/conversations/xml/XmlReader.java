package eu.siacs.conversations.xml;

import android.util.Log;
import android.util.Xml;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserException;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

import eu.siacs.conversations.Config;
import eu.siacs.conversations.xmpp.xml.security.XmlObservation;
import eu.siacs.conversations.xmpp.xml.security.StrictXmlTokenReader;
import im.conversations.android.xmpp.ExtensionFactory;
import im.conversations.android.xmpp.model.StreamElement;

public class XmlReader implements Closeable {
	private final XmlPullParser parser;
	private final StrictXmlTokenReader strictReader;
	private volatile InputStream is;
	private final boolean observeStream;
	private XmlObservation observation;

	/** Reads trusted XML fragments such as stored payloads; never applies stream-level policy. */
	public XmlReader() {
		this(false);
	}

	/**
	 * Reads an untrusted XMPP stream. Stream-level rules (whitespace between stanzas, restricted
	 * XML, resource budgets) apply only when the experimental security layer is enabled.
	 */
	public static XmlReader forXmppStream() {
		return new XmlReader(Config.XMPP_XML_SECURITY_LAYER, true);
	}

	/** Reads an untrusted XMPP stream with the legacy observation/diagnostics layer only. */
	static XmlReader forObservationStream() {
		return new XmlReader(false, true);
	}

	XmlReader(final boolean strictStream) {
		this(strictStream, false);
	}

	private XmlReader(final boolean strictStream, final boolean network) {
		this.observeStream = network && !strictStream;
		this.parser = Xml.newPullParser();
		try {
			this.parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true);
		} catch (XmlPullParserException e) {
			Log.d(Config.LOGTAG, "error setting namespace feature on parser");
		}
		this.strictReader = strictStream ? new StrictXmlTokenReader(this.parser) : null;
	}

	public void setInputStream(InputStream inputStream) throws IOException {
		if (inputStream == null) {
			throw new IOException();
		}
		this.is = inputStream;
		reset();
	}

	public void reset() throws IOException {
		final InputStream source;
		synchronized (this) {
			if (this.is == null) throw new IOException();
			finishObservation();
			observation = observeStream ? XmlObservation.open(this.is) : null;
			source = observation == null ? this.is : observation;
		}
		try {
			if (strictReader != null) strictReader.setInput(newUtf8Reader(source));
			else parser.setInput(newUtf8Reader(source));
		} catch (XmlPullParserException e) {
			finishObservation();
			throw new IOException("error resetting parser", e);
		}
	}

	private synchronized void finishObservation() {
		if (observation != null) observation.finish();
		observation = null;
	}

	private static InputStreamReader newUtf8Reader(final InputStream inputStream) {
		return new InputStreamReader(
				inputStream,
				StandardCharsets.UTF_8
						.newDecoder()
						.onMalformedInput(CodingErrorAction.REPORT)
						.onUnmappableCharacter(CodingErrorAction.REPORT));
	}

	@Override
	public synchronized void close() {
		finishObservation();
		this.is = null;
	}

	public Tag readTag() throws IOException {
		if (strictReader != null) {
			return this.is == null ? null : strictReader.readTag();
		}
		try {
			while (this.is != null && parser.next() != XmlPullParser.END_DOCUMENT) {
				if (parser.getEventType() == XmlPullParser.START_TAG) {
					Tag tag = Tag.start(parser.getName());
					final String xmlns = parser.getNamespace();
					for (int i = 0; i < parser.getAttributeCount(); ++i) {
						final String prefix = parser.getAttributePrefix(i);
						String name;
						if (prefix != null && !prefix.isEmpty()) {
							name = prefix+":"+parser.getAttributeName(i);
						} else {
							name = parser.getAttributeName(i);
						}
						tag.setAttribute(name,parser.getAttributeValue(i));
					}
					if (xmlns != null) {
						tag.setAttribute("xmlns", xmlns);
					}
					return tag;
				} else if (parser.getEventType() == XmlPullParser.END_TAG) {
					return Tag.end(parser.getName());
				} else if (parser.getEventType() == XmlPullParser.TEXT) {
					return Tag.no(parser.getText());
				}
			}

		} catch (Throwable throwable) {
			throw new IOException("xml parser mishandled "+throwable.getClass().getSimpleName()+"("+throwable.getMessage()+")", throwable);
		}
		return null;
	}

	public <T extends StreamElement> T readElement(final Tag current, final Class<T> clazz)
			throws IOException {
		final Element element = readElement(current);
		if (clazz.isInstance(element)) {
			return clazz.cast(element);
		}
		throw new IOException(
				String.format("Read unexpected {%s}%s", element.getNamespace(), element.getName()));
	}

	public Element readElement(final Tag currentTag) throws IOException {
		return readElement(currentTag, 1);
	}

	private Element readElement(final Tag currentTag, final int depth) throws IOException {
		if (depth > 64) {
			throw new IOException("XML element depth limit exceeded");
		}
		final var attributes = currentTag.getAttributes();
		final var namespace = attributes.get("xmlns");
		final var name = currentTag.getName();
		final Element element = ExtensionFactory.create(name, namespace);
		element.setAttributes(currentTag.getAttributes());
		Tag nextTag = this.readTag();
		if (nextTag == null) {
			throw new IOException("interrupted mid tag");
		}
		if (nextTag.isNo()) {
			element.setContent(nextTag.getName());
			nextTag = this.readTag();
			if (nextTag == null) {
				throw new IOException("interrupted mid tag");
			}
		}
		while (!nextTag.isEnd(element.getName())) {
			if (!nextTag.isNo()) {
				Element child = this.readElement(nextTag, depth + 1);
				element.addChild(child);
			}
			nextTag = this.readTag();
			if (nextTag == null) {
				throw new IOException("interrupted mid tag");
			}
		}
		return element;
	}
}
