package com.servicedesk.service.ai.agent.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.servicedesk.common.api.AiToolSpec;
import com.servicedesk.common.context.LoginUser;
import com.servicedesk.entity.enums.AgentStepStatus;
import com.servicedesk.entity.enums.Role;
import com.servicedesk.service.ai.agent.tool.AgentToolRegistry.ValidatedToolCall;

/**
 * Agent 工具注册表单元测试：不启动 Spring，用替身工具覆盖校验、身份参数丢弃、
 * 角色裁剪与派发拦截。
 */
class AgentToolRegistryTest {

    /** 真实 JSON 解析器。 */
    private final ObjectMapper objectMapper = new ObjectMapper();

    /** 被测注册表。 */
    private AgentToolRegistry registry;

    /** 只读设备查询工具替身。 */
    private StubTool getDeviceTool;

    /** 只读知识检索工具替身。 */
    private StubTool searchKnowledgeTool;

    /** 写派单工具替身，仅主管与管理员可用。 */
    private StubTool assignTicketTool;

    /**
     * 组装注册表并加载三个替身工具。
     */
    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        getDeviceTool = new StubTool("get_device", "按序列号查询设备", """
                {"type":"object","properties":{"serialNo":{"type":"string"}},"required":["serialNo"]}
                """, false, Set.of(Role.REPORTER, Role.ENGINEER, Role.SUPERVISOR, Role.ADMIN));
        searchKnowledgeTool = new StubTool("search_knowledge", "检索知识库", """
                {"type":"object","properties":{"query":{"type":"string"},"topK":{"type":"number"}},"required":["query"]}
                """, false, Set.of(Role.REPORTER, Role.ENGINEER, Role.SUPERVISOR, Role.ADMIN));
        assignTicketTool = new StubTool("assign_ticket", "派单", """
                {"type":"object","properties":{
                  "ticketId":{"type":"integer"},
                  "assigneeId":{"type":"integer"},
                  "urgency":{"type":"string","enum":["P1","P2","P3"]}
                },"required":["ticketId","assigneeId"]}
                """, true, Set.of(Role.SUPERVISOR, Role.ADMIN));

        ObjectProvider<AgentTool> provider = mock(ObjectProvider.class);
        when(provider.orderedStream()).thenReturn(Stream.of(getDeviceTool, searchKnowledgeTool, assignTicketTool));
        registry = new AgentToolRegistry(provider, objectMapper);
        registry.initTools();
    }

    /**
     * 未知工具返回可读错误，不抛异常。
     */
    @Test
    @DisplayName("校验：未知工具返回可读错误")
    void shouldRejectUnknownTool() {
        ValidatedToolCall result = registry.validateAndNormalize("no_such_tool", objectMapper.createObjectNode());

        assertThat(result.isValid()).isFalse();
        assertThat(result.tool()).isNull();
        assertThat(result.arguments()).isNull();
        assertThat(result.error()).contains("未知工具");
    }

    /**
     * 缺失必填参数返回可读错误。
     */
    @Test
    @DisplayName("校验：缺失必填参数返回可读错误")
    void shouldRejectMissingRequiredField() {
        ValidatedToolCall result = registry.validateAndNormalize("get_device", objectMapper.createObjectNode());

        assertThat(result.isValid()).isFalse();
        assertThat(result.error()).contains("缺少必填参数").contains("serialNo");
    }

    /**
     * 字段类型不符返回可读错误。
     */
    @Test
    @DisplayName("校验：参数类型不符返回可读错误")
    void shouldRejectTypeMismatch() {
        ObjectNode arguments = objectMapper.createObjectNode();
        arguments.put("serialNo", 123);

        ValidatedToolCall result = registry.validateAndNormalize("get_device", arguments);

        assertThat(result.isValid()).isFalse();
        assertThat(result.error()).contains("serialNo").contains("类型不符").contains("string");
    }

    /**
     * 枚举取值非法返回可读错误并列出可选值。
     */
    @Test
    @DisplayName("校验：枚举取值非法返回可读错误")
    void shouldRejectIllegalEnumValue() {
        ObjectNode arguments = objectMapper.createObjectNode();
        arguments.put("ticketId", 1);
        arguments.put("assigneeId", 2);
        arguments.put("urgency", "P9");

        ValidatedToolCall result = registry.validateAndNormalize("assign_ticket", arguments);

        assertThat(result.isValid()).isFalse();
        assertThat(result.error()).contains("urgency").contains("取值非法").contains("P1/P2/P3");
    }

    /**
     * 非对象入参按格式错误拒绝。
     */
    @Test
    @DisplayName("校验：非对象入参按格式错误拒绝")
    void shouldRejectNonObjectArguments() {
        ValidatedToolCall result = registry.validateAndNormalize("get_device",
                objectMapper.getNodeFactory().textNode("SN-1"));

        assertThat(result.isValid()).isFalse();
        assertThat(result.error()).contains("JSON 对象");
    }

    /**
     * 身份参数一律丢弃，仅保留合法业务参数；值为 null 的可选字段也归一为未传。
     */
    @Test
    @DisplayName("归一化：身份参数被丢弃，null 可选字段被移除")
    void shouldStripIdentityParametersAndNullFields() {
        ObjectNode arguments = objectMapper.createObjectNode();
        arguments.put("query", "空压机异响怎么排查");
        arguments.putNull("topK");
        arguments.put("userId", 999L);
        arguments.put("tenantId", 888L);
        arguments.put("reporterId", 777L);
        arguments.put("operator_id", 666L);

        ValidatedToolCall result = registry.validateAndNormalize("search_knowledge", arguments);

        assertThat(result.isValid()).isTrue();
        assertThat(result.tool()).isSameAs(searchKnowledgeTool);
        assertThat(result.arguments().size()).isEqualTo(1);
        assertThat(result.arguments().get("query").asText()).isEqualTo("空压机异响怎么排查");
        assertThat(result.arguments().has("userId")).isFalse();
        assertThat(result.arguments().has("tenantId")).isFalse();
        assertThat(result.arguments().has("reporterId")).isFalse();
        assertThat(result.arguments().has("operator_id")).isFalse();
    }

    /**
     * 按角色裁剪工具列表：报修人看不到派单工具，主管可以看到。
     */
    @Test
    @DisplayName("裁剪：按当前角色只暴露允许的工具")
    void shouldCropSpecsByRole() {
        List<AiToolSpec> reporterSpecs = registry.listSpecs(operator("REPORTER"));
        List<AiToolSpec> supervisorSpecs = registry.listSpecs(operator("SUPERVISOR"));

        assertThat(reporterSpecs).extracting(AiToolSpec::name)
                .containsExactly("get_device", "search_knowledge");
        assertThat(supervisorSpecs).extracting(AiToolSpec::name)
                .containsExactly("get_device", "search_knowledge", "assign_ticket");
    }

    /**
     * 角色不足调用写工具返回 BLOCKED，且不真正执行工具。
     */
    @Test
    @DisplayName("派发：角色不足调用写工具返回 BLOCKED 且不执行")
    void shouldBlockWhenRoleInsufficient() {
        ObjectNode arguments = objectMapper.createObjectNode();
        arguments.put("ticketId", 1);
        arguments.put("assigneeId", 2);
        AgentToolContext context = new AgentToolContext(1L, 7001L, 1, operator("REPORTER"));

        AgentToolResult result = registry.execute("assign_ticket", context, arguments);

        assertThat(result.status()).isEqualTo(AgentStepStatus.BLOCKED);
        assertThat(assignTicketTool.executed).isFalse();
    }

    /**
     * 角色满足时正常派发工具并返回工具结果。
     */
    @Test
    @DisplayName("派发：角色满足时正常执行并返回结果")
    void shouldDispatchWhenRoleAllowed() {
        ObjectNode arguments = objectMapper.createObjectNode();
        arguments.put("serialNo", "SN-2024-001");
        AgentToolContext context = new AgentToolContext(1L, 7001L, 1, operator("ENGINEER"));

        AgentToolResult result = registry.execute("get_device", context, arguments);

        assertThat(result.status()).isEqualTo(AgentStepStatus.OK);
        assertThat(getDeviceTool.executed).isTrue();
    }

    /**
     * 只读/写属性与允许角色查询口径正确，未知工具返回安全默认值。
     */
    @Test
    @DisplayName("查询：isWrite 与 allowedRoles 对已知与未知工具口径正确")
    void shouldQueryToolMetadata() {
        assertThat(registry.isWrite("assign_ticket")).isTrue();
        assertThat(registry.isWrite("get_device")).isFalse();
        assertThat(registry.isWrite("unknown")).isFalse();
        assertThat(registry.allowedRoles("assign_ticket")).containsExactlyInAnyOrder(Role.SUPERVISOR, Role.ADMIN);
        assertThat(registry.allowedRoles("unknown")).isEmpty();
    }

    /**
     * 工具名重复时启动期直接失败，避免模型请求路由到不确定的实现。
     */
    @Test
    @DisplayName("加载：工具名重复启动期失败")
    @SuppressWarnings("unchecked")
    void shouldFailWhenToolNameDuplicated() {
        ObjectProvider<AgentTool> provider = mock(ObjectProvider.class);
        when(provider.orderedStream()).thenReturn(Stream.of(getDeviceTool, getDeviceTool));
        AgentToolRegistry duplicated = new AgentToolRegistry(provider, objectMapper);

        assertThatThrownBy(duplicated::initTools)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("工具名重复");
    }

    /**
     * 构造登录用户快照。
     *
     * @param role 角色名
     * @return 登录用户
     */
    private LoginUser operator(String role) {
        return new LoginUser(1L, "agent_ut", "测试用户", role, null);
    }

    /**
     * 工具替身：记录是否真正执行，执行结果固定为 OK。
     */
    private static class StubTool implements AgentTool {

        /** 工具名 */
        private final String name;

        /** 用途说明 */
        private final String description;

        /** 参数 Schema */
        private final String parametersSchema;

        /** 是否写工具 */
        private final boolean write;

        /** 允许角色 */
        private final Set<Role> allowedRoles;

        /** 是否被真正调用过 */
        private boolean executed;

        /**
         * 构造工具替身。
         *
         * @param name             工具名
         * @param description      用途说明
         * @param parametersSchema 参数 Schema
         * @param write            是否写工具
         * @param allowedRoles     允许角色
         */
        StubTool(String name, String description, String parametersSchema, boolean write, Set<Role> allowedRoles) {
            this.name = name;
            this.description = description;
            this.parametersSchema = parametersSchema;
            this.write = write;
            this.allowedRoles = allowedRoles;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public String description() {
            return description;
        }

        @Override
        public String parametersSchema() {
            return parametersSchema;
        }

        @Override
        public boolean isWrite() {
            return write;
        }

        @Override
        public Set<Role> allowedRoles() {
            return allowedRoles;
        }

        @Override
        public AgentToolResult execute(AgentToolContext context, JsonNode arguments) {
            executed = true;
            return AgentToolResult.ok(name + "执行成功");
        }
    }
}
