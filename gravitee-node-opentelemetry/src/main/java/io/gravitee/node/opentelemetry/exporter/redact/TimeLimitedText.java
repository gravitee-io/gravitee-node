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

import java.time.Duration;
import lombok.RequiredArgsConstructor;

/**
 * A text that can only be read for a limited time: the only way to stop a regex that backtracks.
 *
 * @author GraviteeSource Team
 */
final class TimeLimitedText implements CharSequence {

    /** Reading the clock at each character would be slower than the match itself. */
    private static final int READS_BETWEEN_CHECKS = 1024;

    private final String text;
    private final Deadline deadline;
    private int reads;

    TimeLimitedText(String text, Deadline deadline) {
        this.text = text;
        this.deadline = deadline;
    }

    @Override
    public char charAt(int index) {
        if (++reads == READS_BETWEEN_CHECKS) {
            reads = 0;
            deadline.check();
        }
        return text.charAt(index);
    }

    @Override
    public int length() {
        return text.length();
    }

    @Override
    public CharSequence subSequence(int start, int end) {
        return text.subSequence(start, end);
    }

    @Override
    public String toString() {
        return text;
    }

    @RequiredArgsConstructor
    static final class Deadline {

        private final long endNanos;

        static Deadline in(Duration duration) {
            return new Deadline(System.nanoTime() + duration.toNanos());
        }

        private void check() {
            if (System.nanoTime() - endNanos > 0) {
                throw new DeadlineExceededException();
            }
        }
    }

    static final class DeadlineExceededException extends RuntimeException {

        private DeadlineExceededException() {
            super("The time allowed to apply the redaction rules is over");
        }
    }
}
