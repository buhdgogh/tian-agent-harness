package com.tianaiagent.config;

import cn.bugstack.wrench.design.framework.link.model2.LinkArmory;
import cn.bugstack.wrench.design.framework.tree.AbstractStrategyRouter;
import org.junit.jupiter.api.Test;
import java.util.Collections;
import static org.assertj.core.api.Assertions.assertThat;

class DesignFrameworkClasspathTest {
    @Test void onlyTheOriginalPatternClassesAreExposedToTheApplication() throws Exception {
        var loader = getClass().getClassLoader();
        assertThat(Collections.list(loader.getResources("org/springframework/boot/SpringApplication.class"))).hasSize(1);
        assertThat(Collections.list(loader.getResources("cn/bugstack/wrench/design/framework/tree/AbstractStrategyRouter.class"))).hasSize(1);
        assertThat(org.springframework.boot.SpringBootVersion.getVersion()).startsWith("3.5.");
        assertThat(LinkArmory.class.getProtectionDomain().getCodeSource().getLocation().toString())
                .doesNotContain("xfg-wrench-starter-design-framework-3.0.0.jar");
        assertThat(AbstractStrategyRouter.class.getProtectionDomain().getCodeSource().getLocation().toString())
                .contains("tian-agent-harness-domain");
    }
}
