package com.creed.simple.testsupport;

import org.apache.camel.CamelContext;
import org.apache.camel.RoutesBuilder;
import org.apache.camel.spi.Resource;
import org.apache.camel.support.PluginHelper;
import org.apache.camel.support.ResourceHelper;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import java.io.InputStream;
import java.io.StringWriter;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Loads <b>the real</b> {@code <route>} elements of a classic Spring-XML file ({@code camel-context.xml},
 * {@code camel/tutorial/*.xml}) into a plain {@link CamelContext}, so a {@code CamelTestSupport} test runs exactly
 * the routes production runs - not a Java-DSL copy that silently drifts from them.
 *
 * <p>Those files cannot be loaded as they are: their routes sit inside {@code <camelContext>} /
 * {@code <routeContext>}, which only the Spring factory beans understand (and that would pull in the whole
 * application context). So the wanted {@code <route>}s are cut out by id and re-wrapped in a bare
 * {@code <routes>} root. camel-xml-io's {@code ModelParser} accepts the {@code http://camel.apache.org/schema/spring}
 * namespace as-is, so the route bodies are not touched.
 *
 * <p>Every {@code ref} (processors, aggregation strategies, {@code executorService}) is resolved from the test's
 * registry when the route starts: bind them in {@code bindToRegistry}. Load only the routes under test - a
 * {@code direct:} endpoint that a test mocks with {@code mockEndpointsAndSkip} needs no consumer.
 */
public final class CamelXmlRoutes {

    private static final String CAMEL_SPRING_NS = "http://camel.apache.org/schema/spring";

    private CamelXmlRoutes() {
    }

    /**
     * @param classpathXml e.g. {@code camel-context.xml} or {@code camel/tutorial/route-api1-basic.xml}
     * @param routeIds     the {@code <route id>}s to load; an unknown id fails fast, naming the ids the file has
     */
    public static RoutesBuilder[] load(CamelContext context, String classpathXml, String... routeIds) throws Exception {
        Map<String, Element> routes = routesById(classpathXml);

        Document out = newFactory().newDocumentBuilder().newDocument();
        Element root = out.createElementNS(CAMEL_SPRING_NS, "routes");
        out.appendChild(root);
        for (String id : routeIds) {
            Element route = routes.get(id);
            if (route == null) {
                throw new IllegalArgumentException(
                        "no <route id=\"" + id + "\"> in " + classpathXml + "; it has " + routes.keySet());
            }
            root.appendChild(out.importNode(route, true));
        }

        // the extension (everything after the FIRST dot of the location) is what makes the RoutesLoader pick the XML DSL
        String name = classpathXml.substring(classpathXml.lastIndexOf('/') + 1, classpathXml.lastIndexOf('.'));
        Resource resource = ResourceHelper.fromString("mem:" + name + ".xml", serialize(out));
        return PluginHelper.getRoutesLoader(context).findRoutesBuilders(resource).toArray(RoutesBuilder[]::new);
    }

    private static Map<String, Element> routesById(String classpathXml) throws Exception {
        try (InputStream in = CamelXmlRoutes.class.getClassLoader().getResourceAsStream(classpathXml)) {
            if (in == null) {
                throw new IllegalArgumentException("not on the classpath: " + classpathXml);
            }
            NodeList nodes = newFactory().newDocumentBuilder().parse(in)
                    .getElementsByTagNameNS(CAMEL_SPRING_NS, "route");
            Map<String, Element> byId = new LinkedHashMap<>();
            for (int i = 0; i < nodes.getLength(); i++) {
                Element route = (Element) nodes.item(i);
                byId.put(route.getAttribute("id"), route);
            }
            return byId;
        }
    }

    private static DocumentBuilderFactory newFactory() throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        return factory;
    }

    private static String serialize(Document document) throws Exception {
        var transformer = TransformerFactory.newInstance().newTransformer();
        transformer.setOutputProperty(OutputKeys.INDENT, "yes");
        StringWriter xml = new StringWriter();
        transformer.transform(new DOMSource(document), new StreamResult(xml));
        return xml.toString();
    }
}
