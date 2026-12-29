package interview.guide.modules.voiceinterview.service;

import interview.guide.modules.voiceinterview.config.VoiceInterviewProperties;
import interview.guide.modules.voiceinterview.dto.ExpressionMetricsSummaryDTO;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("视频面试摘要的可用性与降级")
class VoiceExpressionMetricsServiceTest {
  private final VoiceInterviewProperties settings = new VoiceInterviewProperties();
  private final ObjectMapper json = new ObjectMapper();
  private final VoiceExpressionMetricsService metrics =
      new VoiceExpressionMetricsService(null, settings, json);

  private String sample(int tracked, int count, double ratio, double seconds) {
    return json.writeValueAsString(ExpressionMetricsSummaryDTO.builder()
        .trackedSampleCount(tracked).sampleCount(count).trackingRatio(ratio)
        .durationSeconds(seconds).naturalnessScore(90).build());
  }

  @Test
  @DisplayName("有效帧数、实际跟踪比例和时长分别检查边界")
  void checksAllThresholds() {
    assertThat(metrics.expressionScore(sample(19, 20, .95, 6))).isNull();
    assertThat(metrics.expressionScore(sample(20, 20, 1, 5))).isEqualTo(90);
    assertThat(metrics.expressionScore(sample(21, 60, .35, 5))).isEqualTo(90);
    assertThat(metrics.expressionScore(sample(21, 60, .35, 4.99))).isNull();
    assertThat(metrics.expressionScore(sample(34, 100, .34, 9))).isNull();
    assertThat(metrics.expressionScore(sample(20, 100, .99, 9))).isNull();
    assertThat(metrics.expressionScore(sample(24, 23, 1, 8))).isNull();
  }

  @Test
  @DisplayName("开关关闭时不输出视觉分和模型提示中的视觉摘要")
  void disabledMeansNoVisualAssessment() {
    String saved = sample(30, 50, .6, 9);
    settings.getExpressionAnalysis().setEnabled(false);
    assertThat(metrics.expressionScore(saved)).isNull();
    assertThat(metrics.buildPromptContext(saved)).doesNotContain("naturalnessScore");
    assertThat(metrics.weightedOverallScore(60, saved)).isEqualTo(60);
  }

  @Test
  @DisplayName("摘要缺失或损坏时保留作答得分，权重限制在零到两成")
  void fallsBackAndBoundsTheWeight() {
    String saved = sample(20, 40, .5, 12);
    assertThat(metrics.weightedOverallScore(60, null)).isEqualTo(60);
    assertThat(metrics.weightedOverallScore(60, "{")).isEqualTo(60);
    assertThat(metrics.weightedOverallScore(60, saved)).isEqualTo(63);
    settings.getExpressionAnalysis().setScoreWeight(.9);
    assertThat(metrics.weightedOverallScore(60, saved)).isEqualTo(66);
    settings.getExpressionAnalysis().setScoreWeight(-1);
    assertThat(metrics.weightedOverallScore(60, saved)).isEqualTo(60);
  }
}
