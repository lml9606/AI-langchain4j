package com.example.langchain4j.skill;

import com.example.langchain4j.common.exception.BizException;
import com.example.langchain4j.common.util.JsonUtil;
import com.example.langchain4j.auth.security.UserContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Skill 版本发布校验测评。 */
@ExtendWith(MockitoExtension.class)
class SkillServiceTest {

    @Mock
    private SkillMapper skillMapper;
    @Mock
    private SkillCatalog skillCatalog;

    private SkillService service;
    private AgentSkill skill;

    /** 构造已存在 Skill 和发布服务。 */
    @BeforeEach
    void setUp() {
        UserContext.set("admin", "ADMIN");
        service = new SkillService(skillMapper, skillCatalog);
        skill = new AgentSkill();
        skill.setId(1L);
        skill.setSkillCode(SkillConstants.MERCHANT_QUOTA_USAGE_DIAGNOSIS);
        skill.setRuntimeStatus("ACTIVE");
        when(skillMapper.selectByCodeForUpdate(skill.getSkillCode())).thenReturn(skill);
    }

    /** 清理平台管理员线程上下文。 */
    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    /** 未注册或非白名单工具必须在发布前拒绝，不能进入数据库。 */
    @Test
    void publishRejectsUnauthorizedTool() {
        SkillPublishRequest request = request(List.of("complete_demo_record"));

        assertThatThrownBy(() ->
                service.publish(skill.getSkillCode(), request, "admin"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("只允许 diagnose_merchant_quota_usage");

        verify(skillMapper, never()).insertVersion(any());
    }

    /** 合法发布生成下一个不可变版本、切换指针并写审计。 */
    @Test
    void publishCreatesNextVersionAndMovesPointer() {
        when(skillMapper.selectMaxVersion(1L)).thenReturn(1);
        AtomicReference<AgentSkillVersion> inserted = new AtomicReference<>();
        when(skillMapper.insertVersion(any())).thenAnswer(invocation -> {
            AgentSkillVersion version = invocation.getArgument(0);
            version.setId(22L);
            inserted.set(version);
            return 1;
        });
        when(skillMapper.selectVersion(1L, 2)).thenAnswer(invocation -> inserted.get());
        when(skillMapper.updateCurrentVersion(1L, 22L, 2, "admin")).thenReturn(1);

        AgentSkillVersion version = service.publish(
                skill.getSkillCode(), request(List.of(
                        SkillConstants.TOOL_DIAGNOSE_MERCHANT_QUOTA_USAGE)), "admin");

        assertThat(version.getVersion()).isEqualTo(2);
        assertThat(version.getManifestChecksum()).hasSize(64);
        verify(skillMapper).updateCurrentVersion(1L, 22L, 2, "admin");
        verify(skillMapper).insertAudit(any(SkillAudit.class));
    }

    /** 相同幂等键重复发布返回首次结果，不生成新版本。 */
    @Test
    void publishWithSameIdempotencyKeyReturnsExistingVersion() {
        SkillPublishRequest request = request(List.of(
                SkillConstants.TOOL_DIAGNOSE_MERCHANT_QUOTA_USAGE));
        SkillManifest manifest = new SkillManifest(
                request.routingDescription(), request.examples(), request.allowedRoles(),
                request.allowedTools(), request.systemInstruction());
        SkillAudit audit = new SkillAudit();
        audit.setSkillId(1L);
        audit.setVersionId(22L);
        audit.setAfterChecksum(SkillCatalog.sha256(JsonUtil.toJson(manifest)));
        AgentSkillVersion existing = new AgentSkillVersion();
        existing.setId(22L);
        existing.setVersion(2);
        when(skillMapper.selectAuditByIdempotencyKey("publish-1")).thenReturn(audit);
        when(skillMapper.selectVersionById(22L)).thenReturn(existing);

        AgentSkillVersion result = service.publish(
                skill.getSkillCode(), request, "admin", "publish-1");

        assertThat(result.getVersion()).isEqualTo(2);
        verify(skillMapper, never()).insertVersion(any());
    }

    /** 回滚只能切换到 PUBLISHED 版本。 */
    @Test
    void rollbackRejectsNonPublishedVersion() {
        AgentSkillVersion draft = new AgentSkillVersion();
        draft.setId(3L);
        draft.setVersion(3);
        draft.setStatus("DRAFT");
        when(skillMapper.selectVersion(1L, 3)).thenReturn(draft);

        assertThatThrownBy(() ->
                service.rollback(skill.getSkillCode(), 3, "bad", "admin"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不是 PUBLISHED");

        verify(skillMapper, never()).updateCurrentVersion(anyLong(), anyLong(), anyInt(), anyString());
    }

    /** 构造合法发布请求，仅工具列表由用例替换。 */
    private SkillPublishRequest request(List<String> tools) {
        return new SkillPublishRequest(
                "MERCHANT_QUOTA_DIAGNOSIS",
                "客服查询商户本月报名、额度和交易使用情况",
                List.of("查一下商户 M001 本月为什么没使用额度"),
                List.of("SUPPORT", "ADMIN"),
                tools,
                "只基于查询结果回答",
                "测试发布");
    }
}
