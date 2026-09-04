package com.magicapi.gitsync;

import org.eclipse.jgit.api.Git;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfigureAfter;
import org.springframework.boot.autoconfigure.AutoConfigureBefore;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.ssssssss.magicapi.core.config.MagicAPIProperties;
import org.ssssssss.magicapi.core.interceptor.AuthorizationInterceptor;
import org.ssssssss.magicapi.core.resource.Resource;
import org.ssssssss.magicapi.core.service.MagicResourceService;
import org.ssssssss.magicapi.git.MagicGitProperties;

import javax.sql.DataSource;

/**
 * MagicAPI Git 手动同步插件自动配置
 * <p>
 * 接入方式：项目引入本 starter，且 magic-api 已启用 git 存储
 * （magic-api.resource.type=git）即自动生效，无需任何额外配置。
 * <p>
 * 接管 git 存储资源：本配置通过 {@link AutoConfigureBefore} 抢在官方
 * MagicGitConfiguration 之前注册 {@link GitSyncResource}，官方 magicGitResource
 * 带 @ConditionalOnMissingBean 会自动让位，从而获得两项增强能力：
 * <ol>
 *   <li>保存后是否自动提交推送由 magic-api.git-sync.auto-commit 控制</li>
 *   <li>拉取/提交按编辑器登录用户名匹配个人凭证（数据库表或 yml 列表）</li>
 * </ol>
 * <p>
 * 关闭方式：magic-api.git-sync.enabled=false
 */
@Configuration
@EnableConfigurationProperties({MagicGitSyncProperties.class, MagicGitProperties.class})
@ConditionalOnClass({MagicGitProperties.class, Git.class})
@AutoConfigureBefore(name = "org.ssssssss.magicapi.git.MagicGitConfiguration")
@AutoConfigureAfter(name = "org.ssssssss.magicapi.spring.boot.starter.MagicAPIAutoConfiguration")
@ConditionalOnProperty(name = "magic-api.git-sync.enabled", havingValue = "true", matchIfMissing = true)
public class MagicGitSyncAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public GitRepoHelper magicGitRepoHelper(MagicGitProperties gitProperties,
                                            MagicAPIProperties magicAPIProperties,
                                            MagicGitSyncProperties syncProperties,
                                            ObjectProvider<DataSource> dataSourceProvider,
                                            AuthorizationInterceptor authorizationInterceptor) {
        return new GitRepoHelper(gitProperties, magicAPIProperties, syncProperties,
                dataSourceProvider, authorizationInterceptor);
    }

    /**
     * 增强版 Git 存储资源，顶替官方 GitResource（官方 Bean 带 @ConditionalOnMissingBean）
     */
    @Bean
    @ConditionalOnProperty(prefix = "magic-api", name = "resource.type", havingValue = "git")
    public Resource magicGitResource(GitRepoHelper magicGitRepoHelper,
                                     MagicGitSyncProperties syncProperties) throws Exception {
        return GitSyncResource.of(false, magicGitRepoHelper, syncProperties);
    }

    @Bean
    @ConditionalOnMissingBean
    public MagicGitSyncService magicGitSyncService(GitRepoHelper magicGitRepoHelper,
                                                   MagicResourceService magicResourceService) {
        return new MagicGitSyncService(magicGitRepoHelper, magicResourceService);
    }

    @Bean
    @ConditionalOnMissingBean
    public MagicGitSyncController magicGitSyncController(MagicGitSyncService magicGitSyncService,
                                                         AuthorizationInterceptor authorizationInterceptor) {
        return new MagicGitSyncController(magicGitSyncService, authorizationInterceptor);
    }

    /**
     * 禁止浏览器缓存编辑器配置脚本（config-js），
     * 保证升级插件后刷新页面即可加载到最新的注入脚本
     */
    @Bean
    @ConditionalOnMissingBean
    public MagicConfigJsNoCacheFilter magicConfigJsNoCacheFilter() {
        return new MagicConfigJsNoCacheFilter();
    }
}
