/*
 * Copyright © 2015 The Gravitee team (http://gravitee.io)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.gravitee.node.opentelemetry.exporter.redact;

import io.gravitee.node.api.opentelemetry.redaction.FullMaskingStrategy;
import io.gravitee.node.api.opentelemetry.redaction.MaskingStrategy;
import io.gravitee.node.api.opentelemetry.redaction.PartialMaskingStrategy;
import io.gravitee.node.api.opentelemetry.redaction.RedactionRule;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

final class CompiledRedactionRule {

    private static final String REGEX_PREFIX = "regex:";
    private static final Pattern GLOB_WILDCARD = Pattern.compile("\\*\\*|\\*");
    /**
     * Named group of a value pattern that restricts the masking to the text it captures, e.g. a credential inside a URL.
     * A named group, not any group: an existing pattern may already use an unnamed group for an alternative.
     */
    static final String REDACT_GROUP = "redact";
    private static final String REDACT_GROUP_OPENING = "(?<" + REDACT_GROUP + ">";

    private final Pattern keyPattern;
    private final Pattern valuePattern;
    private final boolean redactsGroupOnly;
    private final MaskingStrategy maskingStrategy;
    private final String effectiveFullMaskReplacement;

    CompiledRedactionRule(RedactionRule rule, String configDefaultReplacement) {
        this.maskingStrategy = rule.maskingStrategy();
        this.effectiveFullMaskReplacement = switch (rule.maskingStrategy()) {
            case FullMaskingStrategy full -> (full == MaskingStrategy.DEFAULT) ? configDefaultReplacement : full.replacement();
            case PartialMaskingStrategy partial -> null;
        };

        String raw = rule.attributeNamePattern();
        if (isShortName(raw)) {
            raw = REGEX_PREFIX + "(.*[._])?" + Pattern.quote(raw) + "$";
        }
        String keyRegex = raw.startsWith(REGEX_PREFIX) ? raw.substring(REGEX_PREFIX.length()) : globToRegex(raw);
        try {
            this.keyPattern = Pattern.compile(keyRegex, Pattern.CASE_INSENSITIVE);
        } catch (PatternSyntaxException e) {
            throw new IllegalArgumentException(
                "Invalid key pattern '" + rule.attributeNamePattern() + "' in RedactionRule: " + e.getMessage(),
                e
            );
        }

        if (rule.valuePattern() != null) {
            try {
                this.valuePattern = Pattern.compile(rule.valuePattern());
            } catch (PatternSyntaxException e) {
                throw new IllegalArgumentException(
                    "Invalid value pattern '" +
                        rule.valuePattern() +
                        "' in RedactionRule for key '" +
                        rule.attributeNamePattern() +
                        "': " +
                        e.getMessage(),
                    e
                );
            }
        } else {
            this.valuePattern = null;
        }
        this.redactsGroupOnly = valuePattern != null && valuePattern.namedGroups().containsKey(REDACT_GROUP);
        if (redactsGroupOnly) {
            validateRedactGroup(rule);
        }
    }

    private void validateRedactGroup(RedactionRule rule) {
        String problem = null;
        if (valuePattern.matcher("").find()) {
            problem = "it matches an empty value, so the mask would be inserted at every position";
        } else if (isRedactGroupRepeated(valuePattern.pattern())) {
            problem =
                "the '" +
                REDACT_GROUP +
                "' group is repeated and Java keeps only the last capture of a repeated group, so the others would leak";
        }
        if (problem != null) {
            throw new IllegalArgumentException(
                "Invalid value pattern '" +
                    rule.valuePattern() +
                    "' in RedactionRule for key '" +
                    rule.attributeNamePattern() +
                    "': " +
                    problem
            );
        }
    }

    /**
     * Tells whether the redact group, or a group enclosing it, is followed by a quantifier that can repeat it.
     */
    private static boolean isRedactGroupRepeated(String regex) {
        Deque<boolean[]> openGroups = new ArrayDeque<>();
        int classDepth = 0;
        int i = 0;
        while (i < regex.length()) {
            char c = regex.charAt(i);
            if (c == '\\') {
                i += 2;
                continue;
            }
            if (classDepth > 0 || c == '[') {
                classDepth = updateClassDepth(classDepth, c);
            } else if (c == '(') {
                openGroup(openGroups, regex, i);
            } else if (c == ')' && closesRepeatedRedactGroup(openGroups, regex, i)) {
                return true;
            }
            i++;
        }
        return false;
    }

    private static int updateClassDepth(int classDepth, char c) {
        if (c == '[') {
            return classDepth + 1;
        }
        return c == ']' ? classDepth - 1 : classDepth;
    }

    private static void openGroup(Deque<boolean[]> openGroups, String regex, int index) {
        boolean[] containsRedactGroup = { regex.startsWith(REDACT_GROUP_OPENING, index) };
        if (containsRedactGroup[0]) {
            openGroups.forEach(enclosing -> enclosing[0] = true);
        }
        openGroups.push(containsRedactGroup);
    }

    private static boolean closesRepeatedRedactGroup(Deque<boolean[]> openGroups, String regex, int closingIndex) {
        return !openGroups.isEmpty() && openGroups.pop()[0] && isRepeatingQuantifier(regex, closingIndex + 1);
    }

    private static boolean isRepeatingQuantifier(String regex, int from) {
        if (from >= regex.length()) {
            return false;
        }
        char quantifier = regex.charAt(from);
        if (quantifier == '+' || quantifier == '*') {
            return true;
        }
        int end = quantifier == '{' ? regex.indexOf('}', from) : -1;
        if (end < 0) {
            return false;
        }
        String bounds = regex.substring(from + 1, end).trim();
        int comma = bounds.indexOf(',');
        try {
            if (comma < 0) {
                return Integer.parseInt(bounds) > 1;
            }
            String max = bounds.substring(comma + 1).trim();
            return max.isEmpty() || Integer.parseInt(max) > 1;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static boolean isShortName(String s) {
        return !s.contains(".") && !s.contains("*") && !s.startsWith(REGEX_PREFIX);
    }

    boolean shouldRedact(String attributeKey, String attributeValue) {
        if (!keyPattern.matcher(attributeKey).matches()) {
            return false;
        }
        if (valuePattern == null) {
            return true;
        }
        if (attributeValue == null) {
            return false;
        }
        return valuePattern.matcher(attributeValue).find();
    }

    boolean redactsGroupOnly() {
        return redactsGroupOnly;
    }

    String applyRedaction(String value) {
        if (redactsGroupOnly && value != null) {
            return maskRedactGroups(value);
        }
        return mask(value);
    }

    private String maskRedactGroups(String value) {
        Matcher matcher = valuePattern.matcher(value);
        var redacted = new StringBuilder(value.length());
        int last = 0;
        while (matcher.find()) {
            int start = matcher.start(REDACT_GROUP);
            if (start < 0) {
                // The pattern matched without the redact group: nothing tells what to keep, so mask the whole value
                return mask(value);
            }
            if (start < last) {
                // Overlapping groups (e.g. in a lookahead): the kept text cannot be told apart, so mask the whole value
                return mask(value);
            }
            redacted.append(value, last, start).append(mask(matcher.group(REDACT_GROUP)));
            last = matcher.end(REDACT_GROUP);
        }
        return redacted.append(value, last, value.length()).toString();
    }

    private String mask(String value) {
        return switch (maskingStrategy) {
            case FullMaskingStrategy full -> effectiveFullMaskReplacement;
            case PartialMaskingStrategy partial -> {
                String maskChar = partial.maskChar();
                if (value == null) yield maskChar;
                int prefix = partial.prefixLength();
                int suffix = partial.suffixLength();
                if (value.length() <= prefix + suffix) yield maskChar.repeat(value.length());
                yield value.substring(0, prefix) +
                maskChar.repeat(value.length() - prefix - suffix) +
                value.substring(value.length() - suffix);
            }
        };
    }

    private static String globToRegex(String glob) {
        var sb = new StringBuilder("^");
        var m = GLOB_WILDCARD.matcher(glob);
        int last = 0;
        while (m.find()) {
            sb.append(Pattern.quote(glob.substring(last, m.start())));
            sb.append(m.end() - m.start() == 2 ? ".*" : "[^.]*");
            last = m.end();
        }
        sb.append(Pattern.quote(glob.substring(last)));
        return sb.append("$").toString();
    }
}
