package io.github.sukimiya.agileagent.memory.dream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.ClassPathResource;

import io.github.sukimiya.agileagent.memory.MemoryProperties;
import io.github.sukimiya.agileagent.memory.context.TokenEstimator;

class OverviewSelectionTest {

    @Test
    void budgetScalesWithContextWindowAndDeploymentFactor() {
        var remote = new MemoryProperties().getProfile();
        remote.setSelectionWindowShare(0.1);
        remote.setDeployment(MemoryProperties.Profile.Deployment.REMOTE);
        remote.setRemoteSelectionFactor(1.0);
        assertThat(OverviewSelection.budgetTokens(1_000, remote)).isEqualTo(100);
        assertThat(OverviewSelection.budgetTokens(4_000, remote)).isEqualTo(400);

        var local = new MemoryProperties().getProfile();
        local.setSelectionWindowShare(0.1);
        local.setDeployment(MemoryProperties.Profile.Deployment.LOCAL);
        local.setLocalSelectionFactor(0.5);
        assertThat(OverviewSelection.budgetTokens(1_000, local)).isEqualTo(50);
        assertThat(OverviewSelection.budgetTokens(4_000, local)).isEqualTo(200);
    }

    @Test
    void selectionPrefersTheQuestionAndDoesNotChangeTheInventory() {
        var inventory = "工号是 W-5518，早先的号码已更正。\n" + "无关的库存句子。".repeat(30);
        var original = inventory;
        var selected = OverviewSelection.select(inventory, "工号是多少", 40);
        assertThat(selected).contains("W-5518");
        assertThat(TokenEstimator.estimate(selected)).isLessThanOrEqualTo(40);
        assertThat(TokenEstimator.estimate(inventory)).isGreaterThan(40);
        assertThat(inventory).isEqualTo(original);
        assertThat(selected).isNotEqualTo(inventory);
    }

    @Test
    void fullInventoryIsSelectedWhenItFits() {
        var inventory = "希望使用中文。";
        assertThat(OverviewSelection.select(inventory, "其他问题", 800)).isEqualTo(inventory);
    }

    @Test
    void shareAndFactorMustBeConfigurable() {
        var profile = new MemoryProperties().getProfile();
        assertThat(profile.getSelectionWindowShare()).isEqualTo(0.05);
        assertThat(profile.getDeployment()).isEqualTo(MemoryProperties.Profile.Deployment.REMOTE);
        assertThat(profile.getRemoteSelectionFactor()).isEqualTo(1.0);
        assertThat(profile.getLocalSelectionFactor()).isEqualTo(1.0);
        assertThatThrownBy(() -> profile.setSelectionWindowShare(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> profile.setLocalSelectionFactor(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MemoryProperties().getAutoDream().setMaxExperiences(0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(new MemoryProperties().getAutoDream().isEnabled()).isTrue();
    }

    @Test
    void autoDreamSwitchDefaultsOnAndBindsOff() throws Exception {
        assertThat(new MemoryProperties().getAutoDream().isEnabled()).isTrue();

        var sources = new YamlPropertySourceLoader().load("app", new ClassPathResource("application.yml"));
        var declared = new LinkedHashMap<String, String>();
        for (var source : sources) {
            if (source.getSource() instanceof Map<?, ?> map) {
                map.forEach((k, v) -> {
                    if (k.toString().startsWith("app.memory.autodream.")) {
                        declared.put(k.toString(), String.valueOf(v));
                    }
                });
            }
        }
        assertThat(declared).containsEntry("app.memory.autodream.enabled", "true");
        var fromYaml = new MemoryProperties();
        new Binder(new MapConfigurationPropertySource(declared)).bind("app.memory", Bindable.ofInstance(fromYaml));
        assertThat(fromYaml.getAutoDream().isEnabled()).isTrue();

        var turnedOff = new MemoryProperties();
        new Binder(new MapConfigurationPropertySource(Map.of("app.memory.autodream.enabled", "false")))
                .bind("app.memory", Bindable.ofInstance(turnedOff));
        assertThat(turnedOff.getAutoDream().isEnabled()).isFalse();
    }
}
