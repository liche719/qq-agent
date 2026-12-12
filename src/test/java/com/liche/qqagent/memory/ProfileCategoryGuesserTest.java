package com.liche.qqagent.memory;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 画像类别猜测（2026-12-12）：只读规则，不写库。 */
class ProfileCategoryGuesserTest {

    @Test
    void recognizesAcademicContext() {
        assertEquals(ProfileCategoryGuesser.IDENTITY,
                ProfileCategoryGuesser.guess("用户是东莞理工学院计算机专业大三学生，正在准备暑期实习。"));
    }

    @Test
    void recognizesRelationship() {
        assertEquals(ProfileCategoryGuesser.RELATION,
                ProfileCategoryGuesser.guess("用户当初删掉恩儿、选择别人，是因为觉得自己追不上她。"));
    }

    @Test
    void recognizesEmotionalState() {
        assertEquals(ProfileCategoryGuesser.EMOTION,
                ProfileCategoryGuesser.guess("用户觉得这个世界没人懂他，也不会有人在意他在想什么。"));
    }

    @Test
    void recognizesPreference() {
        assertEquals(ProfileCategoryGuesser.PREFERENCE,
                ProfileCategoryGuesser.guess("用户喜欢先看现成的图，明确说要画时才画。"));
    }

    @Test
    void recognizesGoal() {
        // 刻意避开"实习/简历"这类身份词：句子同时命中两类时按命中数取胜，
        // 那是规则法的固有模糊处，单测要测的是"纯目标表达"能被认出来。
        assertEquals(ProfileCategoryGuesser.GOAL,
                ProfileCategoryGuesser.guess("用户打算下个月开始准备，目标是先定下来。"));
    }

    @Test
    void fallsBackToOtherWhenNothingMatches() {
        assertEquals(ProfileCategoryGuesser.OTHER,
                ProfileCategoryGuesser.guess("那条消息里提到了 3 个数字。"));
        assertEquals(ProfileCategoryGuesser.OTHER, ProfileCategoryGuesser.guess(""));
        assertEquals(ProfileCategoryGuesser.OTHER, ProfileCategoryGuesser.guess(null));
    }

    /**
     * 多类关键词同时命中时取"命中最多"的那个，而不是先入为主。
     *
     * <p>这条用来钉住平局之外的确定性：句子同时有"实习"(身份) 和"害怕"(情绪) 时，
     * 情绪词更多就该判情绪——因为画像里更有信息量的是他的状态，不是他的简历。
     */
    @Test
    void dominantKeywordGroupWins() {
        assertEquals(ProfileCategoryGuesser.EMOTION,
                ProfileCategoryGuesser.guess("用户害怕、焦虑、觉得累，也担心没人懂，虽然正在准备实习。"));
    }
}
