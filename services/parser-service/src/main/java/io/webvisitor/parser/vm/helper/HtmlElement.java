package io.webvisitor.parser.vm.helper;

import org.graalvm.polyglot.HostAccess;
import org.jsoup.nodes.Element;

import java.util.List;

/**
 * Strictly read-only wrapper around a Jsoup {@link Element} exposed to GraalJS strategies.
 */
public final class HtmlElement {

    private final Element element;

    public HtmlElement(Element element) {
        this.element = element;
    }

    @HostAccess.Export
    public String text() {
        return element.text();
    }

    @HostAccess.Export
    public String attr(String name) {
        if (name == null) {
            return "";
        }
        return element.attr(name);
    }

    @HostAccess.Export
    public String html() {
        return element.html();
    }

    @HostAccess.Export
    public List<HtmlElement> select(String cssSelector) {
        if (cssSelector == null || cssSelector.isBlank()) {
            return List.of();
        }
        return element.select(cssSelector).stream().map(HtmlElement::new).toList();
    }

    @HostAccess.Export
    public HtmlElement selectFirst(String cssSelector) {
        if (cssSelector == null || cssSelector.isBlank()) {
            return null;
        }
        Element found = element.selectFirst(cssSelector);
        return found != null ? new HtmlElement(found) : null;
    }
}
