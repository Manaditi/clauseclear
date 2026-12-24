package agents;

import state.Json;

import java.util.Map;

/**
 * Defensive JSON extraction helper for LLM responses that occasionally wrap JSON in markdown fences
 * or include brief preamble text.
 */
final class JsonOutput {

    private JsonOutput() {}

    static Map<String, Object> parseObject(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("LLM returned an empty JSON response");
        }
        String candidate = stripCodeFence(raw.trim());
        try {
            return Json.parseObject(candidate);
        } catch (RuntimeException firstFailure) {
            int start = candidate.indexOf('{');
            int end = candidate.lastIndexOf('}');
            if (start >= 0 && end > start) {
                return Json.parseObject(candidate.substring(start, end + 1));
            }
            throw firstFailure;
        }
    }

    private static String stripCodeFence(String text) {
        if (!text.startsWith("```")) {
            return text;
        }
        int firstNewline = text.indexOf('\n');
        int lastFence = text.lastIndexOf("```");
        if (firstNewline > 0 && lastFence > firstNewline) {
            return text.substring(firstNewline + 1, lastFence).trim();
        }
        return text;
    }
}
