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
package io.gravitee.node.api.opentelemetry.redaction;

/**
 * Applies redaction rules to a value that is exported outside a span, e.g. in a log.
 *
 * @author GraviteeSource Team
 */
@FunctionalInterface
public interface Redactor {
    /**
     * Applies every rule matching the name, in order.
     *
     * @param name the name the rules are matched on, as if it were the name of a span attribute
     * @param value the value to redact
     * @return the redacted value, or the given one when no rule matches
     * @throws RedactionTimeoutException when applying the rules takes more than one second
     * @throws RedactionException when a rule cannot be applied: the value may hold sensitive data and must not be exported
     */
    String redact(String name, String value);
}
