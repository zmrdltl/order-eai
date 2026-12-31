package eai.parser;

import eai.dto.ParsedOrders;
import java.io.IOException;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

public final class OrderXmlParser {
    public static final int LIMIT = 1024 * 1024;
    private static final Pattern DECLARATION =
            Pattern.compile("^<\\?xml\\s+[^?]*?encoding\\s*=\\s*['\"]([^'\"]+)['\"]", Pattern.CASE_INSENSITIVE);
    private static final Charset KOREAN = Charset.forName("EUC-KR");
    private static final Set<String> HEADER = Set.of("USER_ID", "NAME", "ADDRESS");
    private static final Set<String> ITEM = Set.of("USER_ID", "ITEM_ID", "ITEM_NAME", "PRICE");
    private final DocumentBuilderFactory factory;

    public OrderXmlParser() throws ParserConfigurationException {
        factory = DocumentBuilderFactory.newDefaultInstance();
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        factory.setAttribute("jdk.xml.maxElementDepth", 3);
        factory.setIgnoringComments(true);
        factory.setCoalescing(true);
        factory.setXIncludeAware(false);
        factory.setExpandEntityReferences(false);
    }

    public ParsedOrders parse(byte[] input, String httpCharset) {
        if (input.length > LIMIT) {
            throw new IllegalArgumentException();
        }
        try {
            Charset charset = charset(input, httpCharset);
            var text = charset.newDecoder().decode(ByteBuffer.wrap(input)).toString();
            if (text.startsWith("\uFEFF")) {
                text = text.substring(1);
            }
            // XML 조각에는 최상위 태그가 없어 파싱할 때만 루트를 붙인다.
            String first = text.stripLeading();
            if (first.startsWith("<HEADER>") || first.startsWith("<ITEM>")) {
                text = "<orders>" + text + "</orders>";
            }
            var parser = newParser();
            parser.setErrorHandler(new DefaultHandler());
            var doc = parser.parse(new InputSource(new StringReader(text)));
            Element root = doc.getDocumentElement();
            if (root.hasAttributes()
                    || doc.getChildNodes().getLength() != 1
                    || (doc.getXmlEncoding() != null && !charset.name().equalsIgnoreCase(doc.getXmlEncoding()))) {
                throw new IllegalArgumentException();
            }
            if (!root.getTagName().equals("orders")) {
                throw new IllegalArgumentException();
            }
            return readOrders(root);
        } catch (IOException | SAXException invalid) {
            throw new IllegalArgumentException();
        }
    }

    private static Charset charset(byte[] input, String httpCharset) {
        String encoding = httpCharset;
        // HTTP에서 지정한 문자셋과 XML 선언이 일치하는지는 파싱한 문서에서 검사한다.
        if (encoding == null) {
            var declaration = DECLARATION.matcher(new String(input, StandardCharsets.ISO_8859_1));
            if (declaration.find()) {
                encoding = declaration.group(1);
            }
        }
        if (encoding == null || "UTF-8".equalsIgnoreCase(encoding)) {
            return StandardCharsets.UTF_8;
        }
        if ("EUC-KR".equalsIgnoreCase(encoding)) {
            return KOREAN;
        }
        throw new IllegalArgumentException();
    }

    private static ParsedOrders readOrders(Element root) {
        var matcher = new OrderMatcher();
        for (var row : children(root)) {
            switch (row.getTagName()) {
                case "HEADER" -> {
                    var values = fields(row, HEADER);
                    matcher.addHeader(values.get("USER_ID"), values.get("NAME"), values.get("ADDRESS"));
                }
                case "ITEM" -> {
                    var values = fields(row, ITEM);
                    matcher.addItem(
                            values.get("USER_ID"), values.get("ITEM_ID"), values.get("ITEM_NAME"), values.get("PRICE"));
                }
                default -> throw new IllegalArgumentException();
            }
        }
        return matcher.match();
    }

    private static List<Element> children(Element parent) {
        var result = new ArrayList<Element>();
        for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n.getNodeType() == Node.TEXT_NODE && n.getTextContent().isBlank()) {
                continue;
            }
            if (!(n instanceof Element e) || e.hasAttributes()) {
                throw new IllegalArgumentException();
            }
            result.add(e);
        }
        return result;
    }

    private static Map<String, String> fields(Element parent, Set<String> expected) {
        var values = new HashMap<String, String>();
        for (var field : children(parent)) {
            String tag = field.getTagName();
            if (!expected.contains(tag)
                    || field.getChildNodes().getLength() != 1
                    || field.getFirstChild().getNodeType() != Node.TEXT_NODE
                    || values.put(tag, field.getTextContent()) != null) {
                throw new IllegalArgumentException();
            }
        }
        if (!values.keySet().equals(expected)) {
            throw new IllegalArgumentException();
        }
        return values;
    }

    private synchronized DocumentBuilder newParser() {
        try {
            return factory.newDocumentBuilder();
        } catch (ParserConfigurationException invalidConfig) {
            throw new IllegalStateException(invalidConfig);
        }
    }
}
