package com.whc.fivechess;

import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.whc.fivechess.support.TestWsClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.util.Random;
import java.util.UUID;

/**
 * 聊天历史下发的字节预算回归测试。
 *
 * <p>历史记录只按条数限制时，极端情况下一条下发消息可以到几百 KB（公共 50 条 × 2000 字
 * ≈ 300KB，房间 100 条 ≈ 600KB）。这会让接收缓冲较小的客户端直接以 1009 断开，
 * 表现为「鉴权成功后立刻掉线」，服务端日志里却没有任何异常。这里固化两条约束：
 * 长消息场景下发的总量必须小于预算，且至少保留最近一条。</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ChatHistoryBudgetTests {

    private static final String PASSWORD = "hb123456";
    private static final Random RANDOM = new Random();

    @LocalServerPort
    private int port;

    @Autowired
    private TestRestTemplate rest;
    @Autowired
    private JdbcTemplate jdbc;

    private String marker;

    @AfterEach
    void cleanup() {
        if (marker != null) {
            jdbc.update("delete from chat_public_record where nick = ?", marker);
        }
    }

    private JSONObject post(String path, String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> response =
                rest.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
        return JSONUtil.parseObj(response.getBody());
    }

    @Test
    void longPublicHistoryIsTrimmedSoConnectionSurvives() throws Exception {
        marker = "hb" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        // 6 条最长聊天（每条 2000 个汉字 ≈ 6KB）：不设预算时合计约 36KB，
        // 8KB 收信缓冲的客户端会在鉴权成功后被直接断开
        String big = new String(new char[2000]).replace('\0', '中');
        String now = "2026-12-07 15:00:00";
        for (int i = 0; i < 6; i++) {
            jdbc.update("insert into chat_public_record(player,nick,content,ip,created_at) values (?,?,?,?,?)",
                    1, marker, big, "127.0.0.1", now);
        }

        String login = "hb" + String.format("%06d", RANDOM.nextInt(1000000));
        post("/registerPost", "{\"id\":\"" + login + "\",\"name\":\"" + login + "\",\"password\":\"" + PASSWORD + "\"}");
        JSONObject lo = post("/loginPost", "{\"login\":\"" + login + "\",\"password\":\"" + PASSWORD + "\"}");
        JSONObject content = lo.getJSONObject("content");
        String userId = String.valueOf(content.getInt("id"));

        TestWsClient client = TestWsClient.connectAuthed(port, userId, content.getStr("token"));
        try {
            assertNotNull(client.await("auth-success", 6000), "鉴权应成功");
            // 连接必须仍然存活：这是本次缺陷的直接表现
            Thread.sleep(300);
            org.junit.jupiter.api.Assertions.assertFalse(client.isClosed(),
                    "下发过长的聊天历史后连接不应被对端断开");

            String history = client.await("public-chat-history", 6000);
            org.junit.jupiter.api.Assertions.assertNotNull(history, "鉴权后应下发公共聊天历史");

            JSONArray list = JSONUtil.parseObj(history).getJSONArray("content");
            org.junit.jupiter.api.Assertions.assertNotNull(list);
            org.junit.jupiter.api.Assertions.assertTrue(list.size() >= 1, "至少保留最近一条历史");
            org.junit.jupiter.api.Assertions.assertTrue(list.size() < 6,
                    "6 条最长消息合计远超预算，应被截短，实际 " + list.size() + " 条");

            int bytes = history.getBytes(StandardCharsets.UTF_8).length;
            org.junit.jupiter.api.Assertions.assertTrue(bytes <= 8 * 1024 + 512,
                    "下发的历史消息应控制在预算内，实际 " + bytes + " 字节");
        } finally {
            client.close();
            jdbc.update("delete from user where login = ?", login);
        }
    }

    /** 短消息场景不受预算影响：历史条数应保持原样（这条防的是「预算写得过小把正常历史砍掉」） */
    @Test
    void shortHistoryIsNotTrimmed() throws Exception {
        marker = "hs" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        String now = "2026-12-07 15:00:00";
        for (int i = 0; i < 30; i++) {
            jdbc.update("insert into chat_public_record(player,nick,content,ip,created_at) values (?,?,?,?,?)",
                    1, marker, "短消息" + i, "127.0.0.1", now);
        }

        String login = "hs" + String.format("%06d", RANDOM.nextInt(1000000));
        post("/registerPost", "{\"id\":\"" + login + "\",\"name\":\"" + login + "\",\"password\":\"" + PASSWORD + "\"}");
        JSONObject lo = post("/loginPost", "{\"login\":\"" + login + "\",\"password\":\"" + PASSWORD + "\"}");
        JSONObject content = lo.getJSONObject("content");
        String userId = String.valueOf(content.getInt("id"));

        TestWsClient client = TestWsClient.connectAuthed(port, userId, content.getStr("token"));
        try {
            String history = client.await("public-chat-history", 6000);
            org.junit.jupiter.api.Assertions.assertNotNull(history, "应下发公共聊天历史");
            JSONArray list = JSONUtil.parseObj(history).getJSONArray("content");
            org.junit.jupiter.api.Assertions.assertTrue(list.size() >= 30,
                    "短消息不应被预算截掉，实际 " + list.size() + " 条");
        } finally {
            client.close();
            jdbc.update("delete from user where login = ?", login);
        }
    }

    private static void assertNotNull(Object value, String message) {
        org.junit.jupiter.api.Assertions.assertNotNull(value, message);
    }
}
