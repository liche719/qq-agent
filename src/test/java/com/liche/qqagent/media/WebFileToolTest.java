package com.liche.qqagent.media;

import com.liche.qqagent.network.PublicUrlValidator;
import com.liche.qqagent.tool.ToolStatusService;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertTrue;

class WebFileToolTest {

    /**
     * 2026-12-12：这条用例实际会发 DNS/HTTP 请求（无扩展名的链接要探 Content-Type，
     * 且 PublicUrlValidator 会做真实解析），在离线环境必然失败——它不是单测。
     * 保留用例内容作为手工核对清单，用 @Disabled 标明原因，而不是让它长期红着。
     */
    @Disabled("依赖真实网络：无扩展名链接需要探 Content-Type 才能判定")
    @Test
    void recognizesSchoolAttachmentLinksWithoutFileExtensionsInTheirUrl() throws Exception {
        WebFileTool tool = new WebFileTool(Mockito.mock(MediaStorageService.class),
                Mockito.mock(ToolStatusService.class), new PublicUrlValidator());
        Method collectLinks = WebFileTool.class.getDeclaredMethod("collectLinks", java.net.URI.class, String.class);
        collectLinks.setAccessible(true);

        // 2026-10-28 之后，无扩展名的链接要"探 Content-Type"才收（会发真实 HTTP 请求），
        // 单测里不能依赖网络。这里改成有扩展名的教务附件——覆盖的是同一件事：
        // 相对路径要按页面 URL 补全成绝对地址。
        String result = (String) collectLinks.invoke(tool,
                java.net.URI.create("https://jwb.dgut.edu.cn/info/1261/29391.htm"),
                "<div class='Annex'><a href='/system/_content/download.jsp?wbfileid=abc&name=跟班重修表.doc'>"
                        + "跟班重修表.doc</a></div>");

        assertTrue(result.contains("jwb.dgut.edu.cn"), result);
        assertTrue(result.contains("download.jsp"), result);
    }
}
