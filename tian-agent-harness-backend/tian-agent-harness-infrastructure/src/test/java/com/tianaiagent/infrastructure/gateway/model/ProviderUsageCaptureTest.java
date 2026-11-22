package com.tianaiagent.infrastructure.gateway.model;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ProviderUsageCaptureTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void understandsOpenAiDeepSeekAndAnthropicWithoutCountingCacheWritesAsHits() throws Exception {
        assertThat(ProviderUsageCapture.parse(json.readTree("""
                {"prompt_tokens":100,"completion_tokens":20,"prompt_tokens_details":{"cached_tokens":80}}
                """))).isEqualTo(new ProviderUsageCapture.Totals(100, 20, 80));
        assertThat(ProviderUsageCapture.parse(json.readTree("""
                {"prompt_tokens":100,"completion_tokens":20,"prompt_cache_hit_tokens":60}
                """))).isEqualTo(new ProviderUsageCapture.Totals(100, 20, 60));
        assertThat(ProviderUsageCapture.parse(json.readTree("""
                {"input_tokens":10,"output_tokens":4,"cache_read_input_tokens":60,"cache_creation_input_tokens":30}
                """))).isEqualTo(new ProviderUsageCapture.Totals(100, 4, 60));
    }

    @Test
    void distinguishesUnknownZeroAndInvalidCacheUsage() throws Exception {
        assertThat(ProviderUsageCapture.parse(json.readTree("{\"prompt_tokens\":100}")).cached()).isNull();
        assertThat(ProviderUsageCapture.parse(json.readTree("{\"prompt_tokens\":100,\"prompt_cache_hit_tokens\":0}")).cached()).isZero();
        assertThat(ProviderUsageCapture.parse(json.readTree("{\"prompt_tokens\":10,\"prompt_cache_hit_tokens\":20}")).cached()).isNull();
        assertThat(ProviderUsageCapture.parse(json.readTree("{\"prompt_tokens\":10,\"prompt_cache_hit_tokens\":-1}")).cached()).isNull();
    }
}
