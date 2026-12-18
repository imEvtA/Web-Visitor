package io.webvisitor.parser.vm.helper;

import org.graalvm.polyglot.HostAccess;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;
import org.jsoup.select.Evaluator;

import java.util.List;

/**
 * Strictly read-only wrapper around a Jsoup {@link Element} exposed to GraalJS strategies.
 */
public final class HtmlElement {

    private final Element element;
    private final HtmlHelper helper;

    public HtmlElement(Element element) {
        this(element, null);
    }

    HtmlElement(Element element, HtmlHelper helper) {
        this.element = element;
        this.helper = helper;
    }

    @HostAccess.Export
    public String text() {
        return element.text();
    }

    @HostAccess.Export
    public String attr(String name) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Attribute name must not be null or blank");
        }
        return element.attr(name);
    }

    @HostAccess.Export
    public String html() {
        return element.html();
    }

    @HostAccess.Export
    public List<HtmlElement> select(String cssSelector) {
        Evaluator evaluator = helper != null
                ? helper.resolveSelector(cssSelector)
                : HtmlHelper.parseAndValidateSelector(cssSelector);
        Elements matched = element.select(evaluator);
        return helper != null ? helper.wrapBounded(matched) : HtmlHelper.mapBounded(matched);
    }

    @HostAccess.Export
    public HtmlElement selectFirst(String cssSelector) {
        Evaluator evaluator = helper != null
                ? helper.resolveSelector(cssSelector)
                : HtmlHelper.parseAndValidateSelector(cssSelector);
        Element found = element.selectFirst(evaluator);
        return found != null ? new HtmlElement(found, helper) : null;
    }
}
