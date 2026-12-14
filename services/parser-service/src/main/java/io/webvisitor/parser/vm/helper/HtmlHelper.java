package io.webvisitor.parser.vm.helper;

import org.graalvm.polyglot.HostAccess;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

import java.util.List;

/**
 * Lazy read-only HTML query helper backed by Jsoup for GraalJS {@code ctx.html}.
 */
public final class HtmlHelper {

    private final String rawHtml;
    private Document document;

    public HtmlHelper(String rawHtml) {
        this.rawHtml = rawHtml != null ? rawHtml : "";
    }

    @HostAccess.Export
    public List<HtmlElement> select(String cssSelector) {
        if (cssSelector == null || cssSelector.isBlank()) {
            return List.of();
        }
        return doc().select(cssSelector).stream().map(HtmlElement::new).toList();
    }

    @HostAccess.Export
    public HtmlElement selectFirst(String cssSelector) {
        if (cssSelector == null || cssSelector.isBlank()) {
            return null;
        }
        Element found = doc().selectFirst(cssSelector);
        return found != null ? new HtmlElement(found) : null;
    }

    private Document doc() {
        if (document == null) {
            document = Jsoup.parse(rawHtml);
        }
        return document;
    }
}
