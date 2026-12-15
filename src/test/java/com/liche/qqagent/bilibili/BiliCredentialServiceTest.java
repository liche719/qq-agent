package com.liche.qqagent.bilibili;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 凭据来源优先级（库里 > .env）、扫码 Cookie 入库字段提取、只读/可写判定、状态不泄露凭据。
 */
class BiliCredentialServiceTest {

    private static BiliCredentialRepository repo() {
        return mock(BiliCredentialRepository.class);
    }

    private static BiliCredential stored(String sessdata, String biliJct, String mid, String uname) {
        BiliCredential credential = new BiliCredential();
        credential.setId(BiliCredential.SINGLETON_ID);
        credential.setSessdata(sessdata);
        credential.setBiliJct(biliJct);
        credential.setMid(mid);
        credential.setUname(uname);
        return credential;
    }

    @Test
    void fallsBackToEnvSessdataWhenDatabaseHasNothing() {
        BiliCredentialRepository repo = repo();
        when(repo.findById(BiliCredential.SINGLETON_ID)).thenReturn(Optional.empty());
        BiliCredentialService service = new BiliCredentialService(repo, "env-sess");

        BiliCredential current = service.current();
        assertTrue(current.readable());
        assertFalse(current.writable());
        assertEquals("env-sess", current.getSessdata());

        String cookie = service.cookieHeader();
        assertTrue(cookie.contains("SESSDATA=env-sess"), cookie);
        assertFalse(cookie.contains("bili_jct="), cookie);

        Map<String, Object> status = service.status();
        assertEquals(true, status.get("configured"));
        assertEquals(true, status.get("readable"));
        assertEquals(false, status.get("writable"));
        assertEquals("服务器 .env（只有 SESSDATA）", status.get("source"));
        assertFalse(status.toString().contains("env-sess"), "状态接口不能带出凭据内容：" + status);
    }

    @Test
    void storedCredentialBeatsEnvAndCanWrite() {
        BiliCredentialRepository repo = repo();
        when(repo.findById(BiliCredential.SINGLETON_ID))
                .thenReturn(Optional.of(stored("db-sess", "db-jct", "42", "笨鱼")));
        BiliCredentialService service = new BiliCredentialService(repo, "env-sess");

        BiliCredential current = service.current();
        assertEquals("db-sess", current.getSessdata());
        assertTrue(current.writable());

        String cookie = service.cookieHeader();
        assertTrue(cookie.contains("SESSDATA=db-sess"), cookie);
        assertTrue(cookie.contains("bili_jct=db-jct"), cookie);
        assertTrue(cookie.contains("DedeUserID=42"), cookie);
        assertTrue(cookie.contains("buvid3="), cookie);

        Map<String, Object> status = service.status();
        assertEquals("扫码登录（库里）", status.get("source"));
        assertEquals(true, status.get("writable"));
        assertEquals("笨鱼", status.get("uname"));
        assertEquals("42", status.get("mid"));
        assertFalse(status.toString().contains("db-sess"), "状态接口不能带出凭据内容：" + status);
        assertFalse(status.toString().contains("db-jct"), "状态接口不能带出凭据内容：" + status);
    }

    @Test
    void saveExtractsNeededCookiesFromRawSetCookieString() {
        BiliCredentialRepository repo = repo();
        when(repo.findById(BiliCredential.SINGLETON_ID)).thenReturn(Optional.empty());
        BiliCredentialService service = new BiliCredentialService(repo, "");

        service.save("SESSDATA=s1%2Cx; Path=/; bili_jct=j1; DedeUserID=42; buvid3=b3", "42", "笨鱼");

        ArgumentCaptor<BiliCredential> captor = ArgumentCaptor.forClass(BiliCredential.class);
        verify(repo).save(captor.capture());
        BiliCredential saved = captor.getValue();
        assertEquals(BiliCredential.SINGLETON_ID, saved.getId());
        assertEquals("s1%2Cx", saved.getSessdata());
        assertEquals("j1", saved.getBiliJct());
        assertEquals("42", saved.getMid());
        assertEquals("笨鱼", saved.getUname());
        assertNotNull(saved.getUpdatedAt());
        assertTrue(saved.writable());
    }

    @Test
    void saveWithoutSessdataFailsAndDoesNotTouchRepository() {
        BiliCredentialRepository repo = repo();
        when(repo.findById(BiliCredential.SINGLETON_ID)).thenReturn(Optional.empty());
        BiliCredentialService service = new BiliCredentialService(repo, "");

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> service.save("bili_jct=j1; DedeUserID=42", "42", "笨鱼"));
        assertTrue(error.getMessage().contains("SESSDATA"), error.getMessage());
        verify(repo, never()).save(any());
    }

    @Test
    void saveKeepsExistingMidAndUnameWhenNotProvided() {
        BiliCredentialRepository repo = repo();
        BiliCredential existing = stored("old", "old-jct", "42", "旧昵称");
        when(repo.findById(BiliCredential.SINGLETON_ID)).thenReturn(Optional.of(existing));
        BiliCredentialService service = new BiliCredentialService(repo, "");

        service.save("SESSDATA=new; bili_jct=new-jct", "", "");

        ArgumentCaptor<BiliCredential> captor = ArgumentCaptor.forClass(BiliCredential.class);
        verify(repo).save(captor.capture());
        BiliCredential saved = captor.getValue();
        assertEquals("new", saved.getSessdata());
        assertEquals("new-jct", saved.getBiliJct());
        assertEquals("42", saved.getMid());
        assertEquals("旧昵称", saved.getUname());
    }

    @Test
    void clearDeletesOnlyStoredCredential() {
        BiliCredentialRepository repo = repo();
        BiliCredential existing = stored("s", "j", "42", "笨鱼");
        when(repo.findById(BiliCredential.SINGLETON_ID)).thenReturn(Optional.of(existing));
        new BiliCredentialService(repo, "env-sess").clear();
        verify(repo).delete(existing);
    }

    @Test
    void statusWithoutAnyCredentialReportsNotConfigured() {
        BiliCredentialRepository repo = repo();
        when(repo.findById(BiliCredential.SINGLETON_ID)).thenReturn(Optional.empty());
        Map<String, Object> status = new BiliCredentialService(repo, "").status();
        assertEquals(false, status.get("configured"));
        assertEquals(false, status.get("readable"));
        assertEquals(false, status.get("writable"));
        assertEquals("未配置", status.get("source"));
    }
}
