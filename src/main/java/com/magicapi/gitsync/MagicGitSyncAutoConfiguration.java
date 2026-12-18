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
 * MagicAPI Git 协作增强插件自动配置（magic-api-git-sync-starter 2.0）
 * <p>
 * 接入方式：项目引入本 starter，且 magic-api 已启用 git 存储
 * （magic-api.resource.type=git）即自动生效。
 * <p>
 * 装配内容：
 * <ul>
 *   <li>{@link GitRepoHelper}：仓库操作与提交归属</li>
 *   <li>{@link GitSyncResource}：顶替官方 GitResource（官方 Bean 带 @ConditionalOnMissingBean）</li>
 *   <li>{@link CredentialService}：数据库凭证表（个人用户 → 默认用户 admin；关闭数据库凭证时回退全局账号）</li>
 *   <li>{@link ScriptValidator}：脚本校验（加载前校验 / pre-push 校验 / 导出前校验共用）</li>
 *   <li>{@link DocExportService}：Markdown 接口文档导出</li>
 *   <li>{@link GitHistoryService}：基于提交历史的代码追溯与单接口回退</li>
 *   <li>{@link MagicGitSyncService}：拉取/提交/互斥锁/自动 pull</li>
 *   <li>{@link MagicGitSyncController}：编辑器与钩子调用的 HTTP 接口</li>
 *   <li>{@link GitSyncConflictFilter}：保存链路冲突检测拦截</li>
 * </ul>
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
    public CredentialService magicGitCredentialService(MagicGitSyncProperties syncProperties,
                                                       MagicGitProperties gitProperties,
                                                       ObjectProvider<DataSource> dataSourceProvider) {
        return new CredentialService(syncProperties, gitProperties, dataSourceProvider);
    }

    @Bean
    @ConditionalOnMissingBean
    public ScriptValidator magicGitScriptValidator(ObjectProvider<DataSource> dataSourceProvider) {
        return new ScriptValidator(dataSourceProvider);
    }

    @Bean
    @ConditionalOnMissingBean
    public GitRepoHelper magicGitRepoHelper(MagicGitProperties gitProperties,
                                            MagicAPIProperties magicAPIProperties,
                                            MagicGitSyncProperties syncProperties,
                                            CredentialService credentialService,
                                            AuthorizationInterceptor authorizationInterceptor) {
        return new GitRepoHelper(gitProperties, magicAPIProperties, syncProperties,
                credentialService, authorizationInterceptor);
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
                                                   MagicResourceService magicResourceService,
                                                   MagicGitSyncProperties syncProperties,
                                                   ScriptValidator scriptValidator,
                                                   GitHistoryService gitHistoryService) {
        return new MagicGitSyncService(magicGitRepoHelper, magicResourceService, syncProperties,
                scriptValidator, gitHistoryService);
    }

    @Bean
    @ConditionalOnMissingBean
    public GitHistoryService magicGitHistoryService(GitRepoHelper magicGitRepoHelper,
                                                    MagicResourceService magicResourceService,
                                                    MagicGitSyncProperties syncProperties,
                                                    MagicGitProperties gitProperties,
                                                    CredentialService credentialService) {
        return new GitHistoryService(magicGitRepoHelper, magicResourceService, syncProperties,
                gitProperties, credentialService);
    }

    @Bean
    @ConditionalOnMissingBean
    public DocExportService magicGitDocExportService(MagicResourceService magicResourceService,
                                                     ScriptValidator scriptValidator) {
        return new DocExportService(magicResourceService, scriptValidator);
    }

    @Bean
    @ConditionalOnMissingBean
    public MagicGitSyncController magicGitSyncController(MagicGitSyncService magicGitSyncService,
                                                         CredentialService credentialService,
                                                         DocExportService docExportService,
                                                         ScriptValidator scriptValidator,
                                                         GitHistoryService gitHistoryService,
                                                         MagicGitSyncProperties syncProperties,
                                                         AuthorizationInterceptor authorizationInterceptor) {
        return new MagicGitSyncController(magicGitSyncService, credentialService, docExportService,
                scriptValidator, gitHistoryService, syncProperties, authorizationInterceptor);
    }

    /**
     * 保存链路冲突检测过滤器：拦截编辑器保存请求比对版本哈希，
     * 不一致时拒绝保存返回 409 冲突数据，同时写入提交归属上下文
     */
    @Bean
    @ConditionalOnMissingBean
    public GitSyncConflictFilter magicGitSyncConflictFilter(MagicGitSyncProperties syncProperties,
                                                            ObjectProvider<MagicResourceService> magicResourceServiceProvider,
                                                            AuthorizationInterceptor authorizationInterceptor) {
        return new GitSyncConflictFilter(syncProperties, magicResourceServiceProvider, authorizationInterceptor);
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
