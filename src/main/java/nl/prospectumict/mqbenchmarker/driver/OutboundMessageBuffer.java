/*
 * Copyright 2026 Prospectum-ICT B.V.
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
package nl.prospectumict.mqbenchmarker.driver;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Reusable per-thread outbound message buffer to avoid allocating wrapper objects
 * or HashMaps on the hot path at high message rates.
 */
public final class OutboundMessageBuffer implements HeaderWriter {

    public record HeaderEntry(String name, String value) {}

    private boolean binaryPayload;
    private String textPayload;
    private byte[] binaryBytes;
    private String correlationId;
    private final List<HeaderEntry> headers = new ArrayList<>(16);

    public void resetForNextMessage() {
        this.correlationId = null;
        this.headers.clear();
    }

    public void setTextPayload(String text) {
        this.binaryPayload = false;
        this.textPayload = text;
        this.binaryBytes = null;
    }

    public void setBinaryPayload(byte[] bytes) {
        this.binaryPayload = true;
        this.binaryBytes = bytes;
        this.textPayload = null;
    }

    public void setCorrelationId(String correlationId) {
        this.correlationId = correlationId;
    }

    @Override
    public void putHeader(String name, String value) {
        if (name != null && !name.isEmpty() && value != null) {
            headers.add(new HeaderEntry(name, value));
        }
    }

    public boolean isBinaryPayload() {
        return binaryPayload;
    }

    public String textPayload() {
        return textPayload;
    }

    public byte[] binaryOrUtf8Bytes() {
        if (binaryPayload && binaryBytes != null) {
            return binaryBytes;
        }
        return textPayload != null ? textPayload.getBytes(StandardCharsets.UTF_8) : new byte[0];
    }

    public int wireByteLength() {
        if (binaryPayload && binaryBytes != null) {
            return binaryBytes.length;
        }
        return textPayload != null ? textPayload.length() : 0;
    }

    public String correlationId() {
        return correlationId;
    }

    public boolean hasHeaders() {
        return !headers.isEmpty();
    }

    public List<HeaderEntry> headers() {
        return headers;
    }
}
