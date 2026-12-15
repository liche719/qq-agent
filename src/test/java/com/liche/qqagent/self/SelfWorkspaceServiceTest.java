package com.liche.qqagent.self;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 自主工作区的边界（2026-12-15 补的单测）。
 *
 * <p>这是它唯一能写文件的地方，安全边界必须钉住：越界路径、符号链接逃逸、根目录不能删、大小上限。
 */
class SelfWorkspaceServiceTest {

    private static SelfWorkspaceService service(Path root) {
        return new SelfWorkspaceService(root.toString(), 1024, 1L << 20, 50);
    }

    @Test
    void writeReadAppendAndList(@TempDir Path tmp) {
        SelfWorkspaceService ws = service(tmp.resolve("ws"));
        assertTrue(ws.enabled());
        assertTrue(ws.write("notes/a.md", "hello", false).contains("写入完成"));
        assertTrue(ws.write("notes/a.md", " world", true).contains("追加完成"));
        assertTrue(ws.read("notes/a.md").equals("hello world"));
        assertTrue(ws.list("notes").contains("[文件] a.md"));
        assertTrue(ws.list("").contains("[目录] notes/"));
        ws.delete("notes/a.md");
        assertThrows(IllegalArgumentException.class, () -> ws.read("notes/a.md"));
    }

    @Test
    void parentTraversalIsRejectedAndNothingIsWrittenOutside(@TempDir Path tmp) throws Exception {
        SelfWorkspaceService ws = service(tmp.resolve("ws"));
        Path outside = tmp.resolve("outside.txt");

        assertThrows(IllegalArgumentException.class, () -> ws.write("../outside.txt", "x", false));
        assertThrows(IllegalArgumentException.class, () -> ws.read("../../outside.txt"));
        assertThrows(IllegalArgumentException.class, () -> ws.list(".."));
        assertFalse(Files.exists(outside), "越界路径绝不能写出文件");
    }

    @Test
    void symlinkEscapeIsRejected(@TempDir Path tmp) throws Exception {
        SelfWorkspaceService ws = service(tmp.resolve("ws"));
        Path outside = Files.createDirectories(tmp.resolve("outside"));
        Path link = tmp.resolve("ws").resolve("link");
        try {
            Files.createSymbolicLink(link, outside);
        } catch (Exception | Error unsupported) {
            assumeTrue(false, "当前文件系统不支持创建符号链接，跳过");
        }
        assertThrows(IllegalArgumentException.class, () -> ws.write("link/x.txt", "x", false));
        assertFalse(Files.exists(outside.resolve("x.txt")), "符号链接不能把写入带出工作区");
    }

    @Test
    void workspaceRootCannotBeDeleted(@TempDir Path tmp)  {
        SelfWorkspaceService ws = service(tmp.resolve("ws"));
        assertThrows(IllegalArgumentException.class, () -> ws.delete(""));
        assertThrows(IllegalArgumentException.class, () -> ws.delete("/"));
        assertTrue(Files.isDirectory(tmp.resolve("ws")), "根目录必须还在");
    }

    @Test
    void nonEmptyDirectoryCannotBeDeleted(@TempDir Path tmp) throws Exception {
        SelfWorkspaceService ws = service(tmp.resolve("ws"));
        ws.write("dir/f.txt", "x", false);
        assertThrows(IllegalArgumentException.class, () -> ws.delete("dir"));
        ws.delete("dir/f.txt");
        assertTrue(ws.delete("dir").contains("目录已删"));
    }

    @Test
    void oversizedFileIsRejected(@TempDir Path tmp) {
        SelfWorkspaceService ws = service(tmp.resolve("ws"));
        String big = "字".repeat(500); // UTF-8 3 字节/字 = 1500 字节 > 上限 1024
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> ws.write("big.txt", big, false));
        assertTrue(error.getMessage().contains("超过单文件上限"));
    }
}
