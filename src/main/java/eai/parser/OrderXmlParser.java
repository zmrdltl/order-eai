package eai.parser;

import eai.dto.ParsedOrders;
import eai.model.Order;
import java.io.IOException;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
    private static final List<String> HEADER = List.of("USER_ID", "NAME", "ADDRESS");
    private static final List<String> ITEM = List.of("USER_ID", "ITEM_ID", "ITEM_NAME", "PRICE");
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
            if (doc.getXmlEncoding() != null && !charset.name().equalsIgnoreCase(doc.getXmlEncoding())) {
                throw new InvalidOrderXml("XML 선언과 요청의 문자 인코딩이 다릅니다.");
            }
            if (root.hasAttributes()
                    || doc.getChildNodes().getLength() != 1
                    || !root.getTagName().equals("orders")) {
                throw new InvalidOrderXml("HEADER와 ITEM을 나열하거나 orders 태그로 감싸세요.");
            }
            return readOrders(root);
        } catch (java.nio.charset.CharacterCodingException invalid) {
            throw new InvalidOrderXml("XML의 문자 인코딩을 확인하세요. UTF-8과 EUC-KR을 지원합니다.");
        } catch (IOException | SAXException invalid) {
            throw new InvalidOrderXml("XML 태그의 구조를 확인하세요. DTD와 외부 엔티티는 사용할 수 없습니다.");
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
        throw new InvalidOrderXml("XML의 문자 인코딩을 확인하세요. UTF-8과 EUC-KR을 지원합니다.");
    }

    private static ParsedOrders readOrders(Element root) {
        var matcher = new OrderMatcher();
        for (var row : children(root)) {
            switch (row.getTagName()) {
                case "HEADER" -> {
                    var values = fields(row, HEADER, matcher.nextHeaderIndex());
                    matcher.addHeader(values.get("USER_ID"), values.get("NAME"), values.get("ADDRESS"));
                }
                case "ITEM" -> {
                    var values = fields(row, ITEM, matcher.nextItemIndex());
                    matcher.addItem(
                            values.get("USER_ID"), values.get("ITEM_ID"), values.get("ITEM_NAME"), values.get("PRICE"));
                }
                default -> throw new InvalidOrderXml("주문 행에는 HEADER와 ITEM만 사용할 수 있습니다.");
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
                throw new InvalidOrderXml("XML 요소의 속성과 태그 밖의 텍스트는 허용하지 않습니다.");
            }
            result.add(e);
        }
        return result;
    }

    private static Map<String, String> fields(Element parent, List<String> expected, int index) {
        var values = new HashMap<String, String>();
        for (var field : children(parent)) {
            String tag = field.getTagName();
            if (!expected.contains(tag)) {
                throw new InvalidOrderXml(parent.getTagName() + " " + index + "번에 지원하지 않는 필드가 있습니다.");
            }
            if (values.containsKey(tag)) {
                throw fieldError(parent, index, tag, "필드가 중복됐습니다.");
            }
            if (field.hasChildNodes()
                    && (field.getChildNodes().getLength() != 1
                            || field.getFirstChild().getNodeType() != Node.TEXT_NODE)) {
                throw fieldError(parent, index, tag, "필드에는 텍스트만 입력하세요.");
            }
            String value = field.getTextContent();
            try {
                Order.checkText(value);
            } catch (Order.InvalidField invalid) {
                throw fieldError(parent, index, tag, invalid.getMessage());
            }
            values.put(tag, value);
        }
        for (String tag : expected) {
            if (!values.containsKey(tag)) {
                throw fieldError(parent, index, tag, "필드가 없습니다.");
            }
        }
        return values;
    }

    private static InvalidOrderXml fieldError(Element row, int index, String tag, String reason) {
        return new InvalidOrderXml(row.getTagName() + " " + index + "번의 " + tag + " " + reason);
    }

    private synchronized DocumentBuilder newParser() {
        try {
            return factory.newDocumentBuilder();
        } catch (ParserConfigurationException invalidConfig) {
            throw new IllegalStateException(invalidConfig);
        }
    }
}
