package com.zdan.paimengaicodemother;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;

@SpringBootTest
// 关闭冒烟测试的任务恢复器，避免它处理同库的集成测试任务。
@DirtiesContext
class PaimengAiCodeMotherApplicationTests {

    @Test
    void contextLoads() {
    }

}
