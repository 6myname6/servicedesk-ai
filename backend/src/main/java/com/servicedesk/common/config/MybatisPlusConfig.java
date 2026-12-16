package com.servicedesk.common.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.InnerInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.OptimisticLockerInnerInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.TenantLineInnerInterceptor;
import com.servicedesk.common.tenant.TenantLineHandler;

import lombok.RequiredArgsConstructor;

@Configuration
@RequiredArgsConstructor
public class MybatisPlusConfig {
	// 单页最大条数，防止前端传过大数字拖垮数据库
	private static final long MAX_LIMIT = 100L;

	// 租户条件注入器，作用于未豁免的业务表
	private final TenantLineHandler tenantLineHandler;

	@Bean
	public MybatisPlusInterceptor mybatisPlusInterceptor() {
		MybatisPlusInterceptor interceptor = new MybatisPlusInterceptor();
		// 多租户插件必须排在分页之前：先按租户过滤再分页，否则总数与页内容都会算进其他租户
		interceptor.addInnerInterceptor(new TenantLineInnerInterceptor(tenantLineHandler));
		interceptor.addInnerInterceptor(new OptimisticLockerInnerInterceptor());// 乐观锁拦截器插件
		// 分页插件：多个内部拦截器时，分页放在最后
		interceptor.addInnerInterceptor(paginationInnerInterceptor());
		return interceptor;
	}

	private InnerInterceptor paginationInnerInterceptor() {
		PaginationInnerInterceptor p = new PaginationInnerInterceptor(DbType.MYSQL);
		// 设置单页上限，页码越界行为
		p.setMaxLimit(MAX_LIMIT);
		p.setOverflow(false);
		return p;
	}
}
