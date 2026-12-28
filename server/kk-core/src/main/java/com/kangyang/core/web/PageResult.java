package com.kangyang.core.web;

import java.util.List;

/**
 * 分页响应。只回必要字段，不把 MyBatis-Plus 的 Page 整个暴露给前端。
 */
public record PageResult<T>(long total, long page, long size, List<T> records) {
}
