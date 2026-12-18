package io.webvisitor.parser.vm.helper;

import org.graalvm.polyglot.HostAccess;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;
import org.jsoup.select.Evaluator;
import org.jsoup.select.QueryParser;
import org.jsoup.select.Selector;

import java.lang.reflect.Field;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Lazy read-only HTML query helper backed by Jsoup for GraalJS {@code ctx.html}.
 * Blocks regex-based and DOM-mutating Jsoup selectors at both lexical and AST levels.
 */
public final class HtmlHelper {

    static final int MAX_SELECTOR_LENGTH = 512;
    static final int MAX_SELECT_RESULTS = 10_000;
    static final int MAX_SELECTOR_CACHE_SIZE = 256;

    private final String rawHtml;
    private final Map<String, Evaluator> selectorCache = new HashMap<>();
    private Document document;

    public HtmlHelper(String rawHtml) {
        this.rawHtml = Objects.requireNonNull(rawHtml, "rawHtml must not be null");
    }

    @HostAccess.Export
    public List<HtmlElement> select(String cssSelector) {
        Evaluator evaluator = resolveSelector(cssSelector);
        Elements matched = doc().select(evaluator);
        return wrapBounded(matched);
    }

    @HostAccess.Export
    public HtmlElement selectFirst(String cssSelector) {
        Evaluator evaluator = resolveSelector(cssSelector);
        Element found = doc().selectFirst(evaluator);
        return found != null ? new HtmlElement(found, this) : null;
    }

    Evaluator resolveSelector(String cssSelector) {
        Evaluator cached = selectorCache.get(cssSelector);
        if (cached != null) {
            return cached;
        }
        Evaluator parsed = parseAndValidateSelector(cssSelector);
        if (selectorCache.size() < MAX_SELECTOR_CACHE_SIZE) {
            selectorCache.put(cssSelector, parsed);
        }
        return parsed;
    }

    List<HtmlElement> wrapBounded(Elements matched) {
        if (matched.size() > MAX_SELECT_RESULTS) {
            throw new IllegalStateException(
                    "CSS selector matched " + matched.size() + " elements, exceeding limit " + MAX_SELECT_RESULTS
            );
        }
        return matched.stream().map(el -> new HtmlElement(el, this)).toList();
    }

    static List<HtmlElement> mapBounded(Elements matched) {
        if (matched.size() > MAX_SELECT_RESULTS) {
            throw new IllegalStateException(
                    "CSS selector matched " + matched.size() + " elements, exceeding limit " + MAX_SELECT_RESULTS
            );
        }
        return matched.stream().map(HtmlElement::new).toList();
    }

    static void validateSelector(String cssSelector) {
        if (cssSelector == null || cssSelector.isBlank()) {
            throw new IllegalArgumentException("CSS selector must not be null or blank");
        }
        if (cssSelector.length() > MAX_SELECTOR_LENGTH) {
            throw new IllegalArgumentException(
                    "CSS selector exceeds max length of " + MAX_SELECTOR_LENGTH + " characters"
            );
        }
        if (cssSelector.indexOf('\\') >= 0) {
            throw new IllegalArgumentException(
                    "CSS backslash escapes are forbidden in sandbox"
            );
        }
        if (cssSelector.contains("~=")) {
            throw new IllegalArgumentException(
                    "Attribute regex selectors (~=) are forbidden in sandbox"
            );
        }
        String lower = cssSelector.toLowerCase(Locale.ROOT);
        if (lower.contains(":matches")) {
            throw new IllegalArgumentException(
                    "Regex pseudo-selectors (:matches*) are forbidden in sandbox"
            );
        }
        if (lower.contains(":matchtext")) {
            throw new IllegalArgumentException(
                    "DOM-mutating pseudo-selector (:matchText) is forbidden in sandbox"
            );
        }
    }

    static Evaluator parseAndValidateSelector(String cssSelector) {
        validateSelector(cssSelector);
        Evaluator root;
        try {
            root = QueryParser.parse(cssSelector);
        } catch (Selector.SelectorParseException | IllegalArgumentException ex) {
            throw new IllegalArgumentException("Invalid CSS selector: " + ex.getMessage(), ex);
        }
        Set<Evaluator> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        validateEvaluatorAst(root, visited);
        return root;
    }

    private static void validateEvaluatorAst(Evaluator evaluator, Set<Evaluator> visited) {
        if (evaluator == null || !visited.add(evaluator)) {
            return;
        }
        if (isForbiddenEvaluator(evaluator)) {
            throw new IllegalArgumentException(
                    "Selector evaluator '" + evaluator.getClass().getSimpleName() + "' is forbidden in sandbox"
            );
        }
        Class<?> cls = evaluator.getClass();
        while (cls != null && Evaluator.class.isAssignableFrom(cls)) {
            for (Field field : cls.getDeclaredFields()) {
                Class<?> fieldType = field.getType();
                if (Evaluator.class.isAssignableFrom(fieldType) || Iterable.class.isAssignableFrom(fieldType)) {
                    Object value;
                    try {
                        field.setAccessible(true);
                        value = field.get(evaluator);
                    } catch (ReflectiveOperationException | SecurityException ex) {
                        throw new IllegalStateException("Failed to inspect Jsoup Evaluator AST", ex);
                    }
                    if (value instanceof Evaluator child) {
                        validateEvaluatorAst(child, visited);
                    } else if (value instanceof Iterable<?> children) {
                        for (Object item : children) {
                            if (item instanceof Evaluator child) {
                                validateEvaluatorAst(child, visited);
                            }
                        }
                    }
                }
            }
            cls = cls.getSuperclass();
        }
    }

    private static boolean isForbiddenEvaluator(Evaluator evaluator) {
        if (evaluator instanceof Evaluator.Matches
                || evaluator instanceof Evaluator.MatchesOwn
                || evaluator instanceof Evaluator.MatchesWholeText
                || evaluator instanceof Evaluator.MatchesWholeOwnText
                || evaluator instanceof Evaluator.AttributeWithValueMatching
                || evaluator instanceof Evaluator.MatchText) {
            return true;
        }
        String simpleName = evaluator.getClass().getSimpleName();
        return simpleName.startsWith("Matches")
                || "AttributeWithValueMatching".equals(simpleName)
                || "MatchText".equals(simpleName);
    }

    private Document doc() {
        if (document == null) {
            document = Jsoup.parse(rawHtml);
        }
        return document;
    }
}
