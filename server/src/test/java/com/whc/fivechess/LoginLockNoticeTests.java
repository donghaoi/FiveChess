package com.whc.fivechess;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.whc.fivechess.security.AbuseGuard;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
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

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 登录失败「还剩几次」提醒 + 锁定倒计时按「分 / 秒」展示的验证。
 *
 * <p>要证明的三件事：</p>
 * <ul>
 *   <li><b>提前两次提醒</b>：连续失败的第 3、4 次（阈值 5 时）必须分别提示「您还有 2 次 / 1 次
 *       重试机会，连续验证失败将锁定账号 5分钟，请谨慎输入。」，而不是等被锁了才告知；</li>
 *   <li><b>锁定当次就要说清</b>：第 5 次失败本身就要返回锁定文案，不能只回一句「密码错误」
 *       让用户再试一次才知道自己被锁了；</li>
 *   <li><b>时长保留秒级精度</b>：4 分 30 秒必须说「4分30秒」而不是四舍五入成「4分钟」；
 *       整分说「5分钟」；不足 1 分钟只说「30秒」；任何情况下都不出现「0 秒 / 0 分钟」。</li>
 * </ul>
 *
 * <p>另外锁死两条「不能退化」的性质：账号不存在与密码错误拿到**完全一样**的提示（否则可枚举账号）；
 * 登录成功要清空计数，之后再错一次仍是普通提示（不能接着上次的剩余次数继续倒数）。</p>
 *
 * <p>限流在测试环境默认关闭（surefire 里 {@code fivechess.security.enabled=false}），
 * 本类按需临时打开并显式设定阈值，结束后恢复默认值，避免影响其它用例。</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LoginLockNoticeTests {

    private static final String PASSWORD = "lkn123456";
    /** 与生产默认值一致：连续失败 5 次锁定 5 分钟 */
    private static final int THRESHOLD = 5;
    private static final long LOCK_MS = 300_000L;
    private static final Random RANDOM = new Random();

    @LocalServerPort
    private int port;
    @Autowired
    private TestRestTemplate rest;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private AbuseGuard abuseGuard;

    private final List<String> logins = new ArrayList<>();

    @BeforeAll
    void checkWiring() {
        assertTrue(port > 0, "随机端口未注入");
        assertNotNull(abuseGuard, "AbuseGuard 未注入");
    }

    @BeforeEach
    void enableGuard() {
        //测试环境默认关闭防护，这里需要真正走「计数 → 锁定」的判定
        AbuseGuard.setEnforced(true);
        //把 IP / 账号维度的频率上限抬高：本类要连错 4~5 次，不能被「操作过于频繁」抢先拦下
        AbuseGuard.setLoginIpLimit(100);
        AbuseGuard.setLoginAccountLimit(100);
        AbuseGuard.setLoginWindowMs(60_000L);
        AbuseGuard.setLoginLockThreshold(THRESHOLD);
        AbuseGuard.setLoginLockMs(LOCK_MS);
        abuseGuard.clearAll();
    }

    @AfterEach
    void restoreGuard() {
        abuseGuard.clearAll();
        //恢复生产默认阈值，并回到「测试环境不启用」的状态
        AbuseGuard.setLoginIpLimit(10);
        AbuseGuard.setLoginAccountLimit(10);
        AbuseGuard.setLoginWindowMs(60_000L);
        AbuseGuard.setLoginLockThreshold(5);
        AbuseGuard.setLoginLockMs(300_000L);
        AbuseGuard.setEnforced(false);
    }

    @AfterAll
    void cleanUp() {
        for (String login : logins) {
            jdbc.update("delete from user where login = ?", login);
        }
    }

    /**
     * 核心用例：阈值 5 次时，第 3 次提示「还有 2 次重试机会」、第 4 次提示「还有 1 次」、
     * 第 5 次直接给出锁定文案，之后每次尝试都按分 / 秒提示剩余时间。
     */
    @Test
    void warnsOnLastTwoAttemptsThenLocks() {
        AbuseGuard guard = new AbuseGuard();
        String acct = "lkn-unit";

        //第 1、2 次失败：离阈值还远，不应出现任何「将被锁定」的提示
        assertNull(guard.recordLoginFailure(acct), "第 1 次失败不应有额外提示");
        assertNull(guard.recordLoginFailure(acct), "第 2 次失败不应有额外提示");

        //第 3 次：还剩 2 次
        String third = guard.recordLoginFailure(acct);
        assertNotNull(third, "第 3 次失败应提示还剩 2 次重试机会");
        assertEquals("账号或密码错误！您还有 2 次重试机会，连续验证失败将锁定账号 5分钟，请谨慎输入。",
                third, "第 3 次失败文案应与产品定义完全一致");

        //第 4 次：还剩 1 次
        String fourth = guard.recordLoginFailure(acct);
        assertNotNull(fourth, "第 4 次失败应提示还剩 1 次重试机会");
        assertEquals("账号或密码错误！您还有 1 次重试机会，连续验证失败将锁定账号 5分钟，请谨慎输入。",
                fourth, "第 4 次失败文案应与产品定义完全一致");

        //第 5 次：本次失败即锁定，必须当场告知，而不是等下一次尝试
        String fifth = guard.recordLoginFailure(acct);
        assertNotNull(fifth, "触发锁定的那一次应直接返回锁定提示");
        assertTrue(fifth.contains("已被临时锁定"), "应给出锁定提示，实际：" + fifth);
        assertTrue(fifth.contains("5分钟"), "锁定时长应按分 / 秒展示，实际：" + fifth);
        assertTrue(guard.isAccountLocked(acct), "连续失败达到阈值应真正锁定账号");

        //锁定期内的登录请求：剩余时间同样按分 / 秒展示
        String blocked = guard.loginBlockReason("10.1.1.1", acct);
        assertNotNull(blocked, "锁定账号应被拒绝登录");
        assertTrue(blocked.contains("分钟后再试"), "剩余时间应带分钟单位，实际：" + blocked);
    }

    /** 时长文案保留秒级精度，整分不带「0秒」，且不会出现「0 分钟 / 0 秒」 */
    @Test
    void durationTextKeepsSecondPrecision() {
        assertEquals("4分30秒", AbuseGuard.durationText(270_000L), "4 分 30 秒不能被四舍五入成 5 分钟");
        assertEquals("5分钟", AbuseGuard.durationText(300_000L), "整分不带「0秒」");
        assertEquals("1分30秒", AbuseGuard.durationText(90_000L));
        assertEquals("30秒", AbuseGuard.durationText(30_000L), "不足 1 分钟只显示秒");
        assertEquals("1秒", AbuseGuard.durationText(0L), "不能出现「0 秒」");
        assertEquals("1秒", AbuseGuard.durationText(400L), "不足 1 秒向上取整为 1 秒");
        assertEquals("1分钟", AbuseGuard.durationText(59_500L), "59.5 秒向上取整为 1 分钟");

        //锁定文案与倒计时都要带秒：90 秒锁定 →「1分30秒」
        AbuseGuard guard = new AbuseGuard();
        AbuseGuard.setLoginLockMs(90_000L);
        firstAttempts(guard, "lkn-round-90", THRESHOLD - 1);
        String locked = guard.recordLoginFailure("lkn-round-90");
        assertNotNull(locked, "第 5 次失败应给出锁定提示");
        assertTrue(locked.contains("1分30秒"), "90 秒锁定应显示 1分30秒，实际：" + locked);

        String blocked = guard.loginBlockReason("10.1.1.2", "lkn-round-90");
        assertNotNull(blocked, "锁定账号应被拒绝登录");
        assertTrue(blocked.contains("1分"), "倒计时同样保留秒级精度，实际：" + blocked);
    }

    /** 登录成功要清空计数：下次再错一次应是普通提示，不能接着上次的剩余次数继续倒数 */
    @Test
    void successResetsCounterSoHintRestarts() {
        AbuseGuard guard = new AbuseGuard();
        String acct = "lkn-reset";
        firstAttempts(guard, acct, THRESHOLD - 2);
        assertNotNull(guard.recordLoginFailure(acct), "第 3 次失败应有提示");

        guard.recordLoginSuccess(acct);
        assertNull(guard.recordLoginFailure(acct), "登录成功后计数应清零，再错一次不应提示剩余次数");
    }

    /** 阈值关闭（0 或负数）时只累计不锁定，也不提示——避免配置成「关闭」后反而开始提醒 */
    @Test
    void disabledThresholdNeverWarnsOrLocks() {
        AbuseGuard guard = new AbuseGuard();
        AbuseGuard.setLoginLockThreshold(0);
        for (int i = 0; i < THRESHOLD + 3; i++) {
            assertNull(guard.recordLoginFailure("lkn-off"), "阈值关闭时不应提示，第 " + (i + 1) + " 次");
        }
        assertFalse(guard.isAccountLocked("lkn-off"), "阈值关闭时不应锁定账号");
        assertNull(guard.loginBlockReason("10.1.1.3", "lkn-off"), "阈值关闭时不应拒绝登录");
    }

    /**
     * 端到端：真实 HTTP 登录接口上的第 3、4、5 次失败提示，以及锁定后的 429 拒绝。
     *
     * <p>这一步验证的是 Controller 确实把 AbuseGuard 的提示拼进了响应，
     * 而不是只改了一个没人调用的方法。</p>
     */
    @Test
    void httpLoginReturnsHintsAndLock() {
        String acct = account();
        register(acct);

        JSONObject first = login(acct, "wrong-password");
        assertEquals(401, first.getInt("code"), "错误密码应被拒绝：" + first);
        assertEquals(AbuseGuard.LOGIN_FAIL_MESSAGE, first.getStr("message"),
                "第 1 次失败只应有默认提示，实际：" + first);

        JSONObject second = login(acct, "wrong-password");
        assertEquals(401, second.getInt("code"));
        assertEquals(AbuseGuard.LOGIN_FAIL_MESSAGE, second.getStr("message"),
                "第 2 次失败只应有默认提示，实际：" + second);

        JSONObject third = login(acct, "wrong-password");
        assertEquals(401, third.getInt("code"));
        assertEquals("账号或密码错误！您还有 2 次重试机会，连续验证失败将锁定账号 5分钟，请谨慎输入。",
                third.getStr("message"), "第 3 次的提示文案不对：" + third);

        JSONObject fourth = login(acct, "wrong-password");
        assertEquals(401, fourth.getInt("code"));
        assertEquals("账号或密码错误！您还有 1 次重试机会，连续验证失败将锁定账号 5分钟，请谨慎输入。",
                fourth.getStr("message"), "第 4 次的提示文案不对：" + fourth);

        JSONObject fifth = login(acct, "wrong-password");
        assertEquals(401, fifth.getInt("code"), "锁定当次仍按登录失败返回 401：" + fifth);
        assertTrue(fifth.getStr("message").contains("已被临时锁定"), "第 5 次应直接告知已锁定：" + fifth);
        assertTrue(fifth.getStr("message").contains("5分钟"), "锁定时长按分 / 秒展示：" + fifth);

        //锁定之后的尝试：429 + 剩余时长，密码正确也不例外
        JSONObject blocked = login(acct, PASSWORD);
        assertEquals(429, blocked.getInt("code"), "锁定期内即使密码正确也应被拒绝：" + blocked);
        assertTrue(blocked.getStr("message").contains("分钟"), "剩余时间应带分钟单位：" + blocked);
        assertNull(blocked.get("content"), "被锁定时不得下发用户信息或令牌");
    }

    /** 账号不存在与密码错误必须拿到完全相同的提示，否则可以靠响应差异枚举账号 */
    @Test
    void unknownAccountGetsSameHintsAsWrongPassword() {
        String acct = account();
        register(acct);
        String ghost = "lkn" + (100000 + RANDOM.nextInt(900000));

        for (int i = 1; i <= 3; i++) {
            JSONObject existing = login(acct, "wrong-password");
            JSONObject missing = login(ghost, "wrong-password");
            assertEquals(existing.getStr("message"), missing.getStr("message"),
                    "第 " + i + " 次失败：账号不存在与密码错误的提示必须一致");
            assertEquals(existing.getInt("code"), missing.getInt("code"));
        }
    }

    // ==================== 辅助方法 ====================

    /** 连续失败 {@code times} 次，返回最后一次的提示（用于把账号推到锁定边缘） */
    private String firstAttempts(AbuseGuard guard, String acct, int times) {
        String last = null;
        for (int i = 0; i < times; i++) {
            last = guard.recordLoginFailure(acct);
        }
        return last;
    }

    private String account() {
        String acct = "lkn" + (100000 + RANDOM.nextInt(900000));
        logins.add(acct);
        return acct;
    }

    private void register(String acct) {
        JSONObject resp = post("/registerPost",
                "{\"id\":\"" + acct + "\",\"name\":\"" + acct + "\",\"password\":\"" + PASSWORD + "\"}");
        assertEquals(200, resp.getInt("code"), "注册失败：" + resp);
    }

    private JSONObject login(String acct, String password) {
        return post("/loginPost", "{\"login\":\"" + acct + "\",\"password\":\"" + password + "\"}");
    }

    private JSONObject post(String path, String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> response =
                rest.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
        return JSONUtil.parseObj(response.getBody());
    }
}
