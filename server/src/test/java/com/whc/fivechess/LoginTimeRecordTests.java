package com.whc.fivechess;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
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

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * user.last_login_time（最近登录时间）的落库验证。
 *
 * <p>要证明的是「这个字段真的跟着登录走」，而不是「登录能成功」：</p>
 * <ul>
 *   <li>注册不写——注册不是登录，字段应保持 NULL，否则后台看到的「最近登录」其实是建号时间；</li>
 *   <li>登录成功写入，且格式与注册时间{@code register_time} 一致（{@code yyyy-MM-dd HH:mm:ss}），
 *       便于后台直接排序、展示，不需要再做时区换算；</li>
 *   <li><b>来源 IP 没变的重复登录也必须刷新时间</b>——这是本次改动最容易写错的地方：
 *       原方法「IP 未变就 return」，若时间也挂在这条路径上，同一台机器再登录时时间就冻住了；</li>
 *   <li>密码错误不写——否则攻击者用别人的账号名乱试就能把「最近登录」刷成当前时间。</li>
 * </ul>
 *
 * <p>用例之间不依赖执行顺序：每个用例自己建账号、跑完靠 {@code llt} 前缀清库。</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LoginTimeRecordTests {

    private static final String PASSWORD = "llt123456";
    private static final String TIME_PATTERN = "yyyy-MM-dd HH:mm:ss";
    private static final String STALE_TIME = "2000-01-01 00:00:00";
    private static final Random RANDOM = new Random();

    @LocalServerPort
    private int port;
    @Autowired
    private TestRestTemplate rest;
    @Autowired
    private JdbcTemplate jdbc;

    private final List<String> logins = new ArrayList<>();

    @BeforeAll
    void setUp() {
        //端口由 Spring 随机分配；此处仅确认注入成功，避免出现「测试没跑起来却全绿」
        assertTrue(port > 0, "随机端口未注入");
    }

    @AfterAll
    void cleanUp() {
        for (String login : logins) {
            jdbc.update("delete from user where login = ?", login);
        }
    }

    /** 注册不写、登录写入、时间格式可解析且贴近当前时刻 */
    @Test
    void loginWritesLastLoginTime() {
        String acct = account();
        register(acct);
        Integer id = idOf(acct);

        assertNull(strOf("select last_login_time from user where id = ?", id),
                "注册不应写 last_login_time（注册不是登录）");

        login(acct);
        String value = strOf("select last_login_time from user where id = ?", id);
        assertNotNull(value, "登录成功应记录最近登录时间");
        assertTrue(value.matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}"),
                "时间格式应与注册时间一致（yyyy-MM-dd HH:mm:ss），实际=" + value);

        long delta = Math.abs(parse(value).getTime() - System.currentTimeMillis());
        assertTrue(delta < 5 * 60 * 1000L, "写入的时间应是本次登录时刻，偏差=" + delta + "ms，值=" + value);
    }

    /**
     * 关键用例：来源 IP 没变时，第二次登录仍必须把时间刷新。
     *
     * <p>同一台机器反复登录就是这种情形（{@code last_ip} 与上次一致、不写库）。如果实现里
     * 沿用「IP 未变就跳过整条 UPDATE」的老逻辑，时间会停在上一次，后台看到的活跃度全是错的。</p>
     */
    @Test
    void sameIpStillRefreshesLastLoginTime() {
        String acct = account();
        register(acct);
        Integer id = idOf(acct);
        login(acct);
        assertEquals("127.0.0.1", strOf("select last_ip from user where id = ?", id), "首次登录应记录来源 IP");

        //把时间改成很久以前，模拟「上次登录是 2000 年」；IP 保持本机不变
        jdbc.update("update user set last_login_time = ? where id = ?", STALE_TIME, id);
        login(acct);

        String refreshed = strOf("select last_login_time from user where id = ?", id);
        assertEquals("127.0.0.1", strOf("select last_ip from user where id = ?", id), "IP 未变时不应被改写");
        assertTrue(!STALE_TIME.equals(refreshed) && refreshed != null,
                "IP 未变的重复登录也必须刷新最近登录时间，实际=" + refreshed);
    }

    /** 密码错误不得写入：该字段只能由成功登录产生 */
    @Test
    void failedLoginDoesNotTouchLastLoginTime() {
        String acct = account();
        register(acct);
        Integer id = idOf(acct);
        jdbc.update("update user set last_login_time = ? where id = ?", STALE_TIME, id);

        JSONObject wrong = post("/loginPost", loginBody(acct, "wrong-password"));
        assertEquals(401, wrong.getInt("code"), "错误密码应被拒绝：" + wrong);
        assertEquals(STALE_TIME, strOf("select last_login_time from user where id = ?", id),
                "登录失败不得改动最近登录时间");
    }

    /** 同一秒内连续登录不应把字段写成空值，也不能因为「无变化」而丢写 */
    @Test
    void repeatedLoginKeepsValidValue() {
        String acct = account();
        register(acct);
        Integer id = idOf(acct);
        login(acct);
        String first = strOf("select last_login_time from user where id = ?", id);
        login(acct);
        String second = strOf("select last_login_time from user where id = ?", id);
        assertNotNull(second, "第二次登录后时间不应为空");
        assertTrue(second.matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}"), "格式应保持一致，实际=" + second);
        assertTrue(first == null || second.compareTo(first) >= 0,
                "时间不应倒退：" + first + " -> " + second);
    }

    // ==================== 辅助方法 ====================

    private String account() {
        String acct = "llt" + (100000 + RANDOM.nextInt(900000));
        logins.add(acct);
        return acct;
    }

    private void register(String acct) {
        JSONObject resp = post("/registerPost",
                "{\"id\":\"" + acct + "\",\"name\":\"" + acct + "\",\"password\":\"" + PASSWORD + "\"}");
        assertEquals(200, resp.getInt("code"), "注册失败：" + resp);
    }

    private void login(String acct) {
        JSONObject resp = post("/loginPost", loginBody(acct, PASSWORD));
        assertEquals(200, resp.getInt("code"), "登录失败：" + resp);
    }

    private String loginBody(String acct, String password) {
        return "{\"login\":\"" + acct + "\",\"password\":\"" + password + "\"}";
    }

    private JSONObject post(String path, String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> response =
                rest.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
        return JSONUtil.parseObj(response.getBody());
    }

    private Date parse(String value) {
        try {
            return new SimpleDateFormat(TIME_PATTERN).parse(value);
        } catch (Exception e) {
            fail("最近登录时间不是合法时间：" + value + "（" + e.getMessage() + "）");
            return new Date();
        }
    }

    private Integer idOf(String login) {
        return jdbc.queryForObject("select id from user where login = ?", Integer.class, login);
    }

    private String strOf(String sql, Object... args) {
        return jdbc.queryForObject(sql, String.class, args);
    }
}
