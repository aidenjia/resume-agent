package com.resumeagent.agent;

import com.fasterxml.jackson.annotation.JsonProperty;

record ModelSettingsInput(
        String baseUrl,
        String model,
        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String apiKey) {
    @Override
    public String toString() {
        return "ModelSettingsInput";
    }
}
