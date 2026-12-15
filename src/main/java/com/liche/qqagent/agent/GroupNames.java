package com.liche.qqagent.agent;

import java.util.List;
import java.util.regex.Pattern;

/**
 * 两姐妹的「名字命中」硬编码表（2026-12-16 按用户要求扩充）。
 *
 * <p>只做**猜测/候选**：命中名字只代表"可能提到了她"；到底是**叫她**还是**只是提到/聊到她/打错同音词**，
 * 由 LLM 在提示词里判断并按不同风格回应（叫她就正常回；只是提到就像偷偷冒个泡那样探个头）。
 */
public final class GroupNames {

    private GroupNames() {
    }

    /** 小汐：本名/小名/昵称/外号/常见同音错字 + 妹妹（哥哥和知夏都这么叫她） */
    private static final List<String> XIAOXI = List.of(
            "小汐", "知汐", "汐汐", "小西", "小希", "小夕", "小溪", "小熙", "小惜", "小曦", "小锡",
            "知西", "知希", "知夕", "知溪", "知熙", "知惜", "知曦",
            "之汐", "之西", "之希", "之夕", "之溪",
            "笨鱼", "鲨鱼", "傻鱼", "啥鱼", "沙鱼", "小鱼", "妹妹");

    /** 知夏：本名/小名/常见同音错字（「姐姐」类见 {@link #zhixiaNamed(String)}） */
    private static final List<String> ZHIXIA = List.of(
            "知夏", "小夏", "夏夏", "知下", "之夏", "至夏", "值夏", "知霞", "知侠");

    /** 「我姐姐/他姐姐/她姐姐/我姐/他姐/她姐/别人姐姐」是在说别人的姐姐，不是指知夏 */
    private static final Pattern NOT_ZHIXIA_SISTER = Pattern.compile("(我|他|她|别人|人家)(的)?姐姐?");

    /** 知夏的「姐姐」称呼：排除上面那些之后，出现「姐姐」或「你姐」就算命中（和小汐说话时称呼知夏） */
    private static final Pattern SISTER_CALL = Pattern.compile("姐姐|你姐");

    /** 这条文本有没有可能提到了小汐（含同音/错字；不做"是否真叫"判断） */
    public static boolean xiaoxiNamed(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        for (String name : XIAOXI) {
            if (text.contains(name)) {
                return true;
            }
        }
        return false;
    }

    /** 这条文本有没有可能提到了知夏（含同音/错字；「姐姐/你姐」排除「我姐姐/他姐姐」等之后算） */
    public static boolean zhixiaNamed(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        String cleaned = NOT_ZHIXIA_SISTER.matcher(text).replaceAll("");
        for (String name : ZHIXIA) {
            if (cleaned.contains(name)) {
                return true;
            }
        }
        return SISTER_CALL.matcher(cleaned).find();
    }
}
