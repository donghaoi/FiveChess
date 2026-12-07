package com.whc.fivechess.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.whc.fivechess.domain.User;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;
import org.springframework.stereotype.Repository;

@Mapper
@Repository
public interface UserMapper extends BaseMapper<User> {

    /**
     * 记录「最近一次登录成功的时间」，需要时同时更新来源 IP（合并成一条 UPDATE）。
     *
     * <p>刻意写成显式 SQL，而不是给 {@link User} 加字段后走 {@code updateById}：
     * MyBatis-Plus 的查询会把实体字段全部列进 {@code SELECT}，一旦老库还没补
     * {@code last_login_time} 列，登录时的账号查询就会因「Unknown column」直接 500。
     * 登录是核心链路，不能因为一个辅助字段而整体不可用。显式 UPDATE 只影响写路径，
     * 缺列时抛异常被调用方捕获，登录照常完成，日志提示补列。</p>
     *
     * @param time 最近登录时间，格式 {@code yyyy-MM-dd HH:mm:ss}
     * @param ip   本次来源 IP；为 {@code null} 表示地址未变或无法解析，本次不改该列
     * @return 受影响行数
     */
    @Update("<script>update `user` set `last_login_time` = #{time}"
            + "<if test='ip != null'>, `last_ip` = #{ip}</if>"
            + " where `id` = #{id}</script>")
    int updateLoginTrace(@Param("id") Integer id, @Param("time") String time, @Param("ip") String ip);
}
