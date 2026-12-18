package ru.rasulov.common.impl.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.TextNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.UUID;

/**
 * The correlation trace of the MCP endpoint: one INFO line per JSON-RPC message with a {@code method}, so that a repeat
 * of a tool call in a client can be told to be a redraw, a transport retry, a new decision of the model or a new
 * dispatch of the server. Only identifiers, names, hashes and numbers reach the line: never argument values, results,
 * plan ids, headers or exception text. Every value that comes from the client is a plain token or the hash of it, so
 * that no input can break the line or make the formatting fail.
 */
final class McpTrace {

    /** The logger name is the switch: an administrator turns the trace on by raising it to INFO. */
    static final String LOGGER = "ru.rasulov.control.mcp.trace";

    static final String META_DISPATCH = "ru.rasulov.control/dispatch";
    static final String META_ATTEMPT = "ru.rasulov.control/attempt";

    private static volatile Logger log = LoggerFactory.getLogger(LOGGER);
    private static final int MAX_TOKEN = 128;

    private McpTrace() {
    }

    /**
     * The seam of tests: the unit-test classpath has no SLF4J provider, so a test swaps in a logger that records.
     *
     * @return the logger that was in use
     */
    static Logger useLogger(Logger replacement) {
        Logger previous = log;
        log = replacement;
        return previous;
    }

    static boolean enabled() {
        return log.isInfoEnabled();
    }

    static String newId() {
        return UUID.randomUUID().toString();
    }

    static long millisSince(long startedNanos) {
        return (System.nanoTime() - startedNanos) / 1_000_000L;
    }

    /** {@code -} for a missing value; the value itself when it is a plain token; otherwise the hash of it. */
    static String token(String value) {
        if (value == null) {
            return "-";
        }
        if (value.length() >= 1 && value.length() <= MAX_TOKEN) {
            boolean plain = true;
            for (int i = 0; i < value.length() && plain; i++) {
                char c = value.charAt(i);
                plain = c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9'
                        || c == '.' || c == '_' || c == ':' || c == '/' || c == '-';
            }
            if (plain) {
                return value;
            }
        }
        return sha16(value);
    }

    /** The JSON-RPC id: {@code -} for a notification, an integer or a plain string as it is, anything else hashed. */
    static String rpcId(JsonNode id) {
        if (id == null || id.isNull()) {
            return "-";
        }
        if (id.isIntegralNumber()) {
            return token(id.asText());
        }
        if (id.isTextual()) {
            return token(id.textValue());
        }
        return sha16(canonical(id));
    }

    /** Fingerprint of the arguments of a tool call: absent and {@code null} arguments are an empty object. */
    static String fingerprint(JsonNode arguments) {
        return sha16(arguments == null || arguments.isNull() ? "{}" : canonical(arguments));
    }

    /** JSON text with the keys of every object sorted; the order of arrays is kept. */
    static String canonical(JsonNode node) {
        StringBuilder text = new StringBuilder();
        appendCanonical(node, text);
        return text.toString();
    }

    private static void appendCanonical(JsonNode node, StringBuilder text) {
        if (node.isObject()) {
            List<String> keys = new ArrayList<String>();
            for (Iterator<String> names = node.fieldNames(); names.hasNext();) {
                keys.add(names.next());
            }
            Collections.sort(keys);
            text.append('{');
            for (int i = 0; i < keys.size(); i++) {
                if (i > 0) {
                    text.append(',');
                }
                text.append(TextNode.valueOf(keys.get(i))).append(':');
                appendCanonical(node.get(keys.get(i)), text);
            }
            text.append('}');
        } else if (node.isArray()) {
            text.append('[');
            for (int i = 0; i < node.size(); i++) {
                if (i > 0) {
                    text.append(',');
                }
                appendCanonical(node.get(i), text);
            }
            text.append(']');
        } else {
            text.append(node);
        }
    }

    static String sha16(String text) {
        byte[] hash;
        try {
            hash = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required of every JVM", e);
        }
        StringBuilder hex = new StringBuilder("sha256:");
        for (int i = 0; i < 8; i++) {
            hex.append(Character.forDigit((hash[i] >> 4) & 0xF, 16)).append(Character.forDigit(hash[i] & 0xF, 16));
        }
        return hex.toString();
    }

    /** What the line of one message holds besides the ids: the data of the call that the message made. */
    static final class Message {
        final String method;
        final String rpcId;
        /** The name asked in {@code params.name} of {@code tools/call}; {@code null} for the other methods. */
        String tool;
        /** The fingerprint of the arguments; {@code null} outside {@code tools/call} or when the trace is off. */
        String args;
        String operationId;

        Message(String method, String rpcId) {
            this.method = method;
            this.rpcId = rpcId;
        }
    }

    static void dispatched(String dispatch, String attempt, String session, int index, int size, Message message,
                           String outcome, long startedNanos) {
        StringBuilder line = new StringBuilder(256)
                .append("mcp dispatch=").append(dispatch)
                .append(" attempt=").append(attempt)
                .append(" session=").append(session)
                .append(" rpcId=").append(message.rpcId)
                .append(" batch=").append(index).append('/').append(size)
                .append(" method=").append(token(message.method))
                .append(" tool=").append(token(message.tool))
                .append(" args=").append(message.args == null ? "-" : message.args)
                .append(" outcome=").append(outcome)
                .append(" ms=").append(millisSince(startedNanos));
        if (message.operationId != null) {
            line.append(" operationId=").append(token(message.operationId));
        }
        log.info(line.toString());
    }

    static void rejected(String attempt, String session, String reason, int chars, long startedNanos) {
        log.info("mcp dispatch=- attempt=" + attempt + " session=" + session + " rejected=" + reason
                + " chars=" + chars + " ms=" + millisSince(startedNanos));
    }
}
