package com.dovideo.service;

import com.dovideo.config.AppProperties;
import org.junit.jupiter.api.Test;

import java.nio.file.Paths;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AudioExtractionServiceTest {

    @Test
    void shouldFormatTimeRangesForShortAndLongVideos() {
        assertEquals("00:00", AudioExtractionService.formatTime(0));
        assertEquals("00:28", AudioExtractionService.formatTime(28));
        assertEquals("05:00", AudioExtractionService.formatTime(300));
        assertEquals("10:00", AudioExtractionService.formatTime(600));
        assertEquals("11:12", AudioExtractionService.formatTime(672));
        assertEquals("01:05:00", AudioExtractionService.formatTime(3900));
    }

    @Test
    void shouldEnforceHardTimeoutAndDestroyHangingSubprocessWithoutBlocking() {
        AudioExtractionService service = new AudioExtractionService(
                new AppProperties(), null, null, null, null);
        String javaBin = Paths.get(System.getProperty("java.home"), "bin", "java").toString();

        long started = System.currentTimeMillis();
        // 使用 java -version 快速成功测试，以及通过极短超时或阻塞命令验证强杀超时
        IllegalStateException ex = assertThrows(IllegalStateException.class, () ->
                service.runProcessWithMillis(
                        List.of(javaBin, "-cp", System.getProperty("java.class.path"),
                                HangingMain.class.getName()),
                        "模拟FFmpeg挂起",
                        250L));
        long elapsed = System.currentTimeMillis() - started;

        assertTrue(ex.getMessage().contains("超时"));
        assertTrue(elapsed < 5000L, "挂起子进程应在超时后立即被强杀返回，实际耗时=" + elapsed + "ms");
    }

    public static final class HangingMain {
        public static void main(String[] args) throws Exception {
            System.out.println("subprocess started and hanging without closing stdout...");
            System.out.flush();
            Thread.sleep(30_000L);
        }
    }
}
