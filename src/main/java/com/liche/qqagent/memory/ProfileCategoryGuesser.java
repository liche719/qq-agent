package com.liche.qqagent.memory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 给一条画像记忆**猜**一个类别（2026-12-12，只读工具，不写库）。
 *
 * <p><b>为什么要它</b>：生产上 87 条 PROFILE 的 {@code category} **全为空**，于是注入时只能
 * 按纯相关性排序——聊技术问题时，"他会幻想自己出意外"这种 importance=5 的条目相关性极低，
 * 永远挤不进那 16 个名额。想做"身份/关系类必带、偏好类按需"的分层，前提是先有类别。
 *
 * <p><b>为什么先做规则而不直接让模型输出</b>：改抽取器的输出字段会动到写入链路，风险大、
 * 也没法验证。先用关键词规则**离线看一眼分布**——如果规则能覆盖八成就够用了；
 * 覆盖不了再考虑上模型，那时候也有基线可比。
 *
 * <p>规则永远只做加法：命中词越多分越高，全部不命中就是「其它」。**不做任何写库动作。**
 */
public final class ProfileCategoryGuesser {

    /** 类别常量：刻意用中文，因为它是给人看的（面板/预览），不参与存储契约 */
    public static final String IDENTITY = "身份学业";
    public static final String RELATION = "关系情感";
    public static final String EMOTION = "情绪心理";
    public static final String PREFERENCE = "偏好习惯";
    public static final String GOAL = "目标计划";
    /** 用户对**助手本身**的要求：外号、形象、别编造、要看视频……（2026-12-14 加的第六类） */
    public static final String ASSISTANT = "助手约定";
    public static final String OTHER = "其它";

    private static final Map<String, List<String>> KEYWORDS = new LinkedHashMap<>();

    static {
        // 2026-12-14 用生产上 87 条真实画像重新校准：原表把"考研 / 课表 / 教室 / 对助手的要求"
        // 这些明显有归属的内容判成了「其它」（26 条）。补词时只加真实出现过的说法，不追大而全。
        KEYWORDS.put(IDENTITY, List.of("学校", "专业", "大学", "学院", "课程", "考试", "绩点", "大三", "大四",
                "计算机", "实习", "简历", "面试", "工作", "研究生", "考研", "院校", "课", "教室", "节次",
                "体育", "老师", "复习", "习题", "数学", "英语", "政治", "背单词", "开发", "项目", "编程",
                "代码", "论文", "奖", "出生", "开发者", "分数", "成绩"));
        KEYWORDS.put(RELATION, List.of("朋友", "家人", "父母", "妈妈", "爸爸", "女朋友", "男朋友", "喜欢的人",
                "对象", "同学", "室友", "恩儿", "关系", "分手", "暗恋", "芊芊"));
        KEYWORDS.put(EMOTION, List.of("自卑", "孤独", "难过", "焦虑", "害怕", "恐惧", "死", "在意", "哭",
                "累", "幼稚", "委屈", "压力", "没人懂", "不重要", "活着", "不想被", "幻想", "期待", "什么都不"));
        KEYWORDS.put(PREFERENCE, List.of("喜欢", "不喜欢", "讨厌", "希望", "偏好", "习惯", "一般", "更愿意",
                "不爱", "爱吃", "爱看", "声音", "美称", "爱称"));
        KEYWORDS.put(GOAL, List.of("计划", "目标", "打算", "准备", "将来", "以后", "想考", "想去", "要靠",
                "决定", "努力"));
        // 关于助手自己的：外号、形象、别编造、要我干什么（和"用户的身份"不是一回事）
        KEYWORDS.put(ASSISTANT, List.of("助手", "笨鱼", "外号", "称呼", "形象", "不要编", "别编", "编造",
                "假装", "独立空间", "工具调用记录", "好好听课", "每天早上"));
    }

    private ProfileCategoryGuesser() {
    }

    /**
     * 猜类别。
     *
     * @param content 记忆正文；null/空白返回 {@link #OTHER}
     */
    public static String guess(String content) {
        if (content == null || content.isBlank()) {
            return OTHER;
        }
        String text = content.toLowerCase(Locale.ROOT);
        String best = OTHER;
        int bestScore = 0;
        for (Map.Entry<String, List<String>> entry : KEYWORDS.entrySet()) {
            int score = 0;
            for (String keyword : entry.getValue()) {
                if (text.contains(keyword)) {
                    score++;
                }
            }
            if (score > bestScore) {
                bestScore = score;
                best = entry.getKey();
            }
        }
        return best;
    }

    /** 猜不出来时给个可读的理由，排障用 */
    public static String explain(String content) {
        String category = guess(content);
        return OTHER.equals(category) ? "没有命中任何关键词" : "命中「" + category + "」的关键词";
    }
}
