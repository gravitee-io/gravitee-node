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
package io.gravitee.node.opentelemetry.exporter.logs;

import com.google.protobuf.CodedInputStream;
import com.google.protobuf.WireFormat;
import io.opentelemetry.exporter.internal.http.HttpSender;
import io.opentelemetry.exporter.internal.marshal.Marshaler;
import io.opentelemetry.sdk.common.CompletableResultCode;
import java.io.IOException;
import java.util.function.Consumer;
import lombok.RequiredArgsConstructor;

/**
 * Reports an error when a collector answers with a success but rejects logs: OpenTelemetry's own exporter only reads the status.
 *
 * @author GraviteeSource Team
 */
@RequiredArgsConstructor
public final class PartialSuccessHttpSender implements HttpSender {

    /** {@code ExportLogsServiceResponse.partial_success} */
    private static final int PARTIAL_SUCCESS_TAG = WireFormat.FieldType.MESSAGE.getWireType() | (1 << 3);
    /** {@code ExportLogsPartialSuccess.rejected_log_records} */
    private static final int REJECTED_LOG_RECORDS_TAG = WireFormat.FieldType.INT64.getWireType() | (1 << 3);

    private final HttpSender delegate;

    @Override
    public void send(Marshaler marshaler, int contentLength, Consumer<Response> onResponse, Consumer<Throwable> onError) {
        delegate.send(
            marshaler,
            contentLength,
            response -> {
                boolean success = response.statusCode() >= 200 && response.statusCode() < 300;
                long rejected = success ? rejectedLogRecords(response) : 0;
                if (rejected > 0) {
                    onError.accept(new IllegalStateException("The collector rejected " + rejected + " log records"));
                } else {
                    onResponse.accept(response);
                }
            },
            onError
        );
    }

    @Override
    public CompletableResultCode shutdown() {
        return delegate.shutdown();
    }

    private static long rejectedLogRecords(Response response) {
        try {
            byte[] partialSuccess = null;
            CodedInputStream body = CodedInputStream.newInstance(response.responseBody());
            for (int tag = body.readTag(); tag != 0; tag = body.readTag()) {
                if (tag == PARTIAL_SUCCESS_TAG) {
                    partialSuccess = body.readByteArray();
                } else {
                    body.skipField(tag);
                }
            }
            if (partialSuccess == null) {
                return 0;
            }
            long rejected = 0;
            CodedInputStream fields = CodedInputStream.newInstance(partialSuccess);
            for (int tag = fields.readTag(); tag != 0; tag = fields.readTag()) {
                if (tag == REJECTED_LOG_RECORDS_TAG) {
                    rejected = fields.readInt64();
                } else {
                    fields.skipField(tag);
                }
            }
            return rejected;
        } catch (IOException e) {
            // Not the protobuf message of the specification: only the status is reliable
            return 0;
        }
    }
}
