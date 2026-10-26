package dev.loyalty.platform.webcard;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class WebCardTextsTest {

    @Test
    void substitutesOnlyKnownTokensAndDoesNotTreatTheTemplateAsAFormatString() {
        WebCardUiProperties ui = new WebCardUiProperties();
        ui.getMessages().setProgress("{progress} / {threshold} %s <b>");
        ui.getMessages().setRewardProgress("Ещё {remaining} %n {remaining}");
        ui.getMessages().setRewardLabel("Награда за {threshold} %s");

        WebCardTexts texts = new WebCardTexts(ui);

        assertThat(texts.progress(6, 8)).isEqualTo("06 / 08 %s <b>");
        assertThat(texts.rewardProgress(2)).isEqualTo("Ещё 2 %n 2");
        assertThat(texts.rewardLabel(8)).isEqualTo("Награда за 8 %s");
        assertThat(texts.progress(100, 8)).isEqualTo("100 / 08 %s <b>");
    }
}
