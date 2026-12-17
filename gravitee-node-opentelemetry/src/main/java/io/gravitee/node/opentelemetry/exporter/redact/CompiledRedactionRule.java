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
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import lombok.CustomLog;

@CustomLog
final class CompiledRedactionRule {

    private static final String REGEX_PREFIX = "regex:";
    private static final Pattern GLOB_WILDCARD = Pattern.compile("\\*\\*|\\*");
    /**
     * Named group of a value pattern that restricts the masking to the text it captures, e.g. a credential inside a URL.
     * A named group, not any group: an existing pattern may already use an unnamed group for an alternative.
     */
    static final String REDACT_GROUP = "redact";
    /**
     * A closing parenthesis followed by a repeating quantifier, possibly with empty quotes in between. Read from the raw
     * pattern on purpose: telling which group the parenthesis closes would require parsing the whole regex syntax.
     */
    private static final Pattern REPEATED_GROUP = Pattern.compile("\\)(?:\\\\[QE])*[+*{]");
    /** An inline flag enabling comments mode, where whitespace and comments may separate a group from its quantifier. */
    private static final Pattern COMMENTS_FLAG = Pattern.compile("\\(\\?[a-zA-Z-]*x");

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
        this.redactsGroupOnly = canRedactGroupOnly(rule);
    }

    /**
     * Masking only the redact group is safe when the group cannot be repeated: Java keeps only the last capture of a
     * repeated group, the earlier ones would stay in clear. When in doubt the whole value is masked, which never leaks.
     */
    private boolean canRedactGroupOnly(RedactionRule rule) {
        if (valuePattern == null || !valuePattern.namedGroups().containsKey(REDACT_GROUP)) {
            return false;
        }
        String regex = valuePattern.pattern();
        if (REPEATED_GROUP.matcher(regex).find() || COMMENTS_FLAG.matcher(regex).find()) {
            log.warn(
                "Redaction rule for key '{}' masks the whole value: value pattern '{}' repeats a group or enables comments mode, " +
                    "so the text captured by '{}' cannot be masked alone safely",
                rule.attributeNamePattern(),
                rule.valuePattern(),
                REDACT_GROUP
            );
            return false;
        }
        return true;
    }

    private static boolean isShortName(String s) {
        return !s.contains(".") && !s.contains("*") && !s.startsWith(REGEX_PREFIX);
    }

    boolean shouldRedact(String attributeKey, String attributeValue) {
        return shouldRedact(attributeKey, attributeValue, attributeValue);
    }

    /** @param readableValue the same value, as the value pattern reads it */
    boolean shouldRedact(String attributeKey, String attributeValue, CharSequence readableValue) {
        if (!keyPattern.matcher(attributeKey).matches()) {
            return false;
        }
        if (valuePattern == null) {
            return true;
        }
        if (attributeValue == null) {
            return false;
        }
        return valuePattern.matcher(readableValue).find();
    }

    boolean redactsGroupOnly() {
        return redactsGroupOnly;
    }

    /** @param readableValue the same value, as the value pattern reads it */
    String applyRedaction(String value, CharSequence readableValue) {
        if (redactsGroupOnly && value != null) {
            return maskRedactGroups(value, readableValue);
        }
        return mask(value);
    }

    private String maskRedactGroups(String value, CharSequence readableValue) {
        Matcher matcher = valuePattern.matcher(readableValue);
        var redacted = new StringBuilder(value.length());
        int last = 0;
        while (matcher.find()) {
            int start = matcher.start(REDACT_GROUP);
            // Nothing to hide in an empty capture, or in an empty match where the group does not take part
            boolean nothingToMask = start < 0 ? matcher.end() == matcher.start() : matcher.end(REDACT_GROUP) == start;
            if (!nothingToMask) {
                // Without the group, or with overlapping captures (e.g. in a lookahead), the kept text cannot be told apart
                if (start < 0 || start < last) {
                    return mask(value);
                }
                redacted.append(value, last, start).append(mask(matcher.group(REDACT_GROUP)));
                last = matcher.end(REDACT_GROUP);
            }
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
