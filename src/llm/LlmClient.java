package llm;

/**
 * Minimal abstraction over an LLM text-generation endpoint so agents stay decoupled from HTTP details.
 */
public interface LlmClient {

    String modelName();

    String generate(String role, String systemPrompt, String userPrompt, boolean jsonMode);

    default String generateJson(String role, String systemPrompt, String userPrompt) {
        return generate(role, systemPrompt, userPrompt, true);
    }

    default String generateText(String role, String systemPrompt, String userPrompt) {
        return generate(role, systemPrompt, userPrompt, false);
    }
}
