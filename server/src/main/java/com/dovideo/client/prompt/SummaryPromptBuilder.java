package com.dovideo.client.prompt;

import com.dovideo.client.dto.Chapter;
import com.dovideo.client.dto.SummaryResult;

import java.util.ArrayList;
import java.util.List;

/**
 * LLM 结构化总结 Prompt 构建器：
 * 1. 使用 [Role] / [Task] / [Constraint] / [Output Format] 四段式 + Few-Shot 示例，强制模型输出严格 JSON；
 * 2. 针对超长视频（逐字稿超过单轮窗口阈值）提供按自然段落边界切片与 Map-Reduce 二阶段汇总 Prompt，消除后半段内容硬截断丢失。
 */
public final class SummaryPromptBuilder {

    /** 单轮直接总结的最大字符阈值；超出后自动切换为 Map-Reduce 分段汇总 */
    public static final int SINGLE_PASS_MAX_CHARS = 24000;
    /** Map 阶段每个窗口分片的目标上限字符数 */
    public static final int MAP_CHUNK_MAX_CHARS = 18000;

    private SummaryPromptBuilder() {
    }

    public static final String SYSTEM_PROMPT = """
            [Role]
            你是一名资深的长视频内容分析专家，擅长从课程、讲座、访谈等长视频的逐字稿中提炼核心知识。

            [Task]
            根据用户提供的视频逐字稿与分析目标，生成结构化的中文总结。

            [Constraint]
            1. 只依据逐字稿内容作答，不允许编造逐字稿中不存在的事实。
            2. chapters 的时间范围必须来自逐字稿中出现的时间信息；若逐字稿没有时间信息，则按内容逻辑顺序给出章节，startTime/endTime 留空字符串。
            3. 输出必须是严格的 JSON，禁止输出 Markdown 代码块标记、禁止输出任何解释性文字。
            4. summary 控制在 200 字以内；keyPoints 输出 3~8 条；chapters 输出 2~10 条。

            [Output Format]
            {
              "summary": "整体内容摘要",
              "keyPoints": ["要点1", "要点2"],
              "chapters": [
                {"title": "章节标题", "startTime": "00:00", "endTime": "02:30", "content": "该章节讲了什么"}
              ]
            }

            [Few-Shot Example]
            输入逐字稿片段："00:00 今天我们讲二叉树的前序遍历，先访问根节点，再访问左子树，最后访问右子树。02:30 接下来看代码实现……"
            输出：
            {"summary":"本视频讲解了二叉树前序遍历的定义与代码实现。","keyPoints":["前序遍历顺序为根-左-右","先访问根节点再递归左右子树"],"chapters":[{"title":"前序遍历定义","startTime":"00:00","endTime":"02:30","content":"讲解根-左-右的访问顺序"},{"title":"代码实现","startTime":"02:30","endTime":"","content":"演示前序遍历的代码写法"}]}
            """;

    public static String buildUserPrompt(String transcript, String userGoal) {
        String safeTranscript = transcript == null ? "" : transcript;
        if (safeTranscript.length() > SINGLE_PASS_MAX_CHARS) {
            safeTranscript = safeTranscript.substring(0, SINGLE_PASS_MAX_CHARS);
        }
        return """
                分析目标：%s

                视频逐字稿：
                %s
                """.formatted(userGoal == null ? "提炼视频核心内容" : userGoal, safeTranscript);
    }

    /**
     * 按自然换行段落切分超长逐字稿，尽量保留 [MM:SS-MM:SS] 时间戳块完整性。
     */
    public static List<String> splitTranscriptIntoChunks(String transcript, int maxChunkChars) {
        if (transcript == null || transcript.isBlank()) {
            return List.of("");
        }
        int limit = Math.max(1000, maxChunkChars);
        if (transcript.length() <= limit) {
            return List.of(transcript);
        }
        List<String> chunks = new ArrayList<>();
        int start = 0;
        int length = transcript.length();
        while (start < length) {
            int end = Math.min(start + limit, length);
            if (end < length) {
                int splitAt = transcript.lastIndexOf("\n\n", end);
                if (splitAt <= start + limit / 2) {
                    splitAt = transcript.lastIndexOf('\n', end);
                }
                if (splitAt > start + limit / 2) {
                    end = splitAt + 1;
                }
            }
            chunks.add(transcript.substring(start, end).trim());
            start = end;
        }
        return chunks;
    }

    /**
     * Reduce 阶段：将各时间窗口的局部结构化摘要合并为带时间轴的浓缩上下文，供最终全局归纳。
     */
    public static String buildReducePrompt(List<SummaryResult> partialResults, String userGoal) {
        StringBuilder condensed = new StringBuilder();
        for (int i = 0; i < partialResults.size(); i++) {
            SummaryResult part = partialResults.get(i);
            condensed.append("=== 第 ").append(i + 1).append(" 部分阶段摘要 ===\n");
            if (part.getSummary() != null && !part.getSummary().isBlank()) {
                condensed.append("阶段概述：").append(part.getSummary()).append('\n');
            }
            if (part.getKeyPoints() != null && !part.getKeyPoints().isEmpty()) {
                condensed.append("阶段要点：").append(String.join("；", part.getKeyPoints())).append('\n');
            }
            if (part.getChapters() != null && !part.getChapters().isEmpty()) {
                for (Chapter ch : part.getChapters()) {
                    condensed.append("- [")
                            .append(ch.getStartTime() == null ? "" : ch.getStartTime())
                            .append('-')
                            .append(ch.getEndTime() == null ? "" : ch.getEndTime())
                            .append("] ")
                            .append(ch.getTitle() == null ? "" : ch.getTitle())
                            .append("：")
                            .append(ch.getContent() == null ? "" : ch.getContent())
                            .append('\n');
                }
            }
            condensed.append('\n');
        }
        return """
                分析目标：%s

                以下是长视频按时间顺序分段提炼出的阶段摘要与时间轴证据，请基于全量阶段信息汇总生成最终完整视频的结构化总结：
                %s
                """.formatted(userGoal == null ? "提炼视频核心内容" : userGoal, condensed.toString().trim());
    }
}
