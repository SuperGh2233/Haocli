package com.haocli.llm;

public class AgnesClient extends AbstractOpenAiCompatibleClient {

    private static final String DEFAULT_BASE_URL = "https://apihub.agnes-ai.com/v1";
    private static final String DEFAULT_MODEL = "agnes-2.0-flash";

    private final String apiKey;
    private final String model;
    private final String apiUrl;

    public AgnesClient(String apiKey, String model, String baseUrl) {
        this.apiKey = apiKey;
        this.model = model != null && !model.isBlank() ? model : DEFAULT_MODEL;
        this.apiUrl = chatCompletionsUrl(baseUrl, DEFAULT_BASE_URL);
    }

    @Override
    protected String getApiUrl() {
        return apiUrl;
    }

    @Override
    protected String getModel() {
        return model;
    }

    @Override
    protected String getApiKey() {
        return apiKey;
    }

    @Override
    public String getModelName() {
        return model;
    }

    @Override
    public String getProviderName() {
        return "agnes";
    }

    @Override
    public int maxContextWindow() {
        return 1_000_000;
    }
}
