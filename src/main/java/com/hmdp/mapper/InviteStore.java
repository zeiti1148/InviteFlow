package com.hmdp.mapper;

import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.*;

import javax.annotation.Resource;

@Repository
public class InviteStore {
    @Resource
    private JdbcTemplate jdbc;

    public JdbcTemplate jdbc() {
        return jdbc;
    }

    public <T> T one(Class<T> type, String sql, Object... args) {
        List<T> rows = jdbc.query(sql, new BeanPropertyRowMapper<>(type), args);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public long id() {
        return jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
    }
}
