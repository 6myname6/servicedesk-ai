package com.servicedesk.service.ai.agent.tool;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.servicedesk.common.api.AiToolSpec;
import com.servicedesk.common.context.LoginUser;
import com.servicedesk.entity.enums.Role;

import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Agent 工具注册表：工具发现、角色裁剪、参数校验与派发的唯一入口。
 *
 * <p>
 * 属于 AI 编排层的工具契约组件。启动时收集容器内全部 {@link AgentTool} Bean 并按工具名索引，
 * 同时预解析参数 JSON Schema；运行期对外提供四件事：按角色裁剪暴露给模型的工具定义、
 * 校验并归一化模型入参、查询只读/写属性与允许角色、执行派发。
 * </p>
 *
 * <p>
 * IO 与依赖：本类不查库、不调用模型、不写 Redis，只在启动期读取一次工具定义；
 * 只依赖 {@link ObjectProvider} 与 {@link ObjectMapper}，禁止依赖业务 Service。
 * 工具本身如何访问数据由其自行按分层约束处理，本类只做契约层校验与派发。
 * </p>
 *
 * <p>
 * 三条硬约束：
 * </p>
 * <ul>
 * <li>模型传入的 {@code userId} / {@code tenantId} / {@code reporterId} 等身份参数一律丢弃，
 * 实际身份只由编排层通过 {@link AgentToolContext} 注入；</li>
 * <li>未知工具、缺失必填、类型不符、枚举非法均返回可读校验错误，由编排层作为 observation
 * 回传模型，不抛 500、不直接暴露给用户；</li>
 * <li>角色不足的调用在派发时直接返回 {@code BLOCKED}，不执行工具、不签发确认令牌。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AgentToolRegistry {

    /**
     * 模型可能伪造的身份参数名集合（含常见下划线写法）。
     *
     * <p>
     * 只包含绝不属于工具业务入参的身份字段：{@code assigneeId} 是派单目标工程师、
     * {@code customerId} 是建单客户，均属于合法业务参数，不能放进本集合。
     * </p>
     */
    private static final Set<String> IDENTITY_PARAMETERS = Set.of(
            "userId", "tenantId", "reporterId", "operatorId",
            "user_id", "tenant_id", "reporter_id", "operator_id");

    /** 工具 Bean 提供者；用 ObjectProvider 允许尚未注册任何工具的阶段也能正常启动 */
    private final ObjectProvider<AgentTool> toolProvider;

    /** JSON 解析器，用于解析工具参数 Schema 与复制入参 */
    private final ObjectMapper objectMapper;

    /** 工具名 → 工具实现，启动时构建为不可变映射 */
    private Map<String, AgentTool> tools = Map.of();

    /** 工具名 → 已解析的参数 JSON Schema，启动时构建为不可变映射 */
    private Map<String, JsonNode> schemas = Map.of();

    /**
     * 启动期加载全部工具 Bean 并预解析参数 Schema。
     *
     * @throws IllegalStateException 工具名重复或参数 Schema 非法时抛出，阻止应用带着坏契约启动
     */
    @PostConstruct
    void initTools() {
        Map<String, AgentTool> toolMap = new LinkedHashMap<>();
        Map<String, JsonNode> schemaMap = new LinkedHashMap<>();
        toolProvider.orderedStream().forEach(tool -> {
            AgentTool previous = toolMap.putIfAbsent(tool.name(), tool);
            if (previous != null) {
                throw new IllegalStateException("Agent 工具名重复：" + tool.name());
            }
            schemaMap.put(tool.name(), parseSchema(tool));
        });
        // 用 unmodifiableMap 保留注册顺序：Map.copyOf 不保证顺序，工具暴露顺序会随 JVM 漂移
        this.tools = Collections.unmodifiableMap(toolMap);
        this.schemas = Collections.unmodifiableMap(schemaMap);
        log.info("Agent工具注册完成，工具数={}", tools.size());
    }

    /**
     * 按当前用户角色裁剪暴露给模型的工具定义列表。
     *
     * <p>
     * 只返回 {@link AgentTool#allowedRoles()} 包含当前角色的工具；
     * 角色无法识别时由 {@link Role#from(String)} 抛 401。
     * </p>
     *
     * @param operator 当前登录用户快照，不能为空
     * @return 暴露给模型的工具定义列表，按注册顺序排列
     */
    public List<AiToolSpec> listSpecs(LoginUser operator) {
        Objects.requireNonNull(operator, "当前登录用户不能为空");
        Role role = Role.from(operator.role());
        List<AiToolSpec> specs = new ArrayList<>();
        for (AgentTool tool : tools.values()) {
            if (tool.allowedRoles().contains(role)) {
                specs.add(new AiToolSpec(tool.name(), tool.description(), tool.parametersSchema()));
            }
        }
        return specs;
    }

    /**
     * 校验并归一化模型请求的工具入参。
     *
     * <p>
     * 归一化规则：非对象入参按格式错误拒绝；对象入参做深拷贝后删除身份参数、
     * 删除值为 null 的可选字段；再按工具参数 Schema 校验缺失必填、类型不符与枚举非法。
     * 返回错误时 {@code tool} 与 {@code arguments} 均为 null。
     * </p>
     *
     * @param toolName  模型请求的工具名，可为空
     * @param arguments 模型输出的入参 JSON，可为 null 或 JSON null
     * @return 校验结果；合法时携带工具实现与归一化后的入参，非法时携带可读错误
     */
    public ValidatedToolCall validateAndNormalize(String toolName, JsonNode arguments) {
        if (toolName == null || toolName.isBlank()) {
            return ValidatedToolCall.invalid("未提供工具名");
        }
        AgentTool tool = tools.get(toolName);
        if (tool == null) {
            return ValidatedToolCall.invalid("未知工具：" + toolName);
        }
        if (arguments != null && !arguments.isNull() && !arguments.isObject()) {
            return ValidatedToolCall.invalid("参数格式错误：应为 JSON 对象");
        }
        ObjectNode normalized = arguments != null && arguments.isObject()
                ? ((ObjectNode) arguments).deepCopy()
                : objectMapper.createObjectNode();
        IDENTITY_PARAMETERS.forEach(normalized::remove);
        removeNullFields(normalized);

        List<String> errors = new ArrayList<>();
        JsonNode schema = schemas.getOrDefault(toolName, objectMapper.createObjectNode());
        validateRequired(schema, normalized, errors);
        validateProperties(schema, normalized, errors);
        if (!errors.isEmpty()) {
            return ValidatedToolCall.invalid(String.join("；", errors));
        }
        return ValidatedToolCall.valid(tool, normalized);
    }

    /**
     * 判断工具是否为写工具。
     *
     * @param toolName 工具名，可为 null
     * @return true 表示写工具；未知工具或只读工具返回 false
     */
    public boolean isWrite(String toolName) {
        AgentTool tool = toolName == null ? null : tools.get(toolName);
        return tool != null && tool.isWrite();
    }

    /**
     * 查询工具允许调用的角色集合。
     *
     * @param toolName 工具名，可为 null
     * @return 不可变角色集合；未知工具返回空集合
     */
    public Set<Role> allowedRoles(String toolName) {
        AgentTool tool = toolName == null ? null : tools.get(toolName);
        return tool == null ? Set.of() : Set.copyOf(tool.allowedRoles());
    }

    /**
     * 写工具挂起前的预校验与影响说明生成。
     *
     * <p>
     * 与 {@link #execute} 共用同一套角色校验：角色不足返回 {@code BLOCKED}，不调用工具；
     * 工具预校验抛出非预期异常时捕获并转为 {@code FAILED}，不向调用方抛 500。
     * 本方法不写库，只用于决定是否签发确认令牌。
     * </p>
     *
     * @param toolName  工具名，应为已通过校验的写工具
     * @param context   工具执行上下文，不能为空
     * @param arguments 已校验并归一化的入参 JSON 对象
     * @return 预校验结果，非 null；OK 时 summary 为影响说明
     */
    public AgentToolResult prepare(String toolName, AgentToolContext context, JsonNode arguments) {
        Objects.requireNonNull(context, "工具执行上下文不能为空");
        AgentTool tool = toolName == null ? null : tools.get(toolName);
        if (tool == null) {
            return AgentToolResult.failed("未找到工具：" + toolName, "未知工具");
        }
        Role role = Role.from(context.operator().role());
        if (!tool.allowedRoles().contains(role)) {
            log.warn("Agent写工具角色不足被拦截，tool={}，role={}，runId={}", toolName, role, context.runId());
            return AgentToolResult.blocked("当前角色无权使用工具 " + toolName, "角色权限不足");
        }
        try {
            AgentToolResult result = tool.prepare(context, arguments);
            if (result == null) {
                log.error("Agent写工具预校验返回空结果，tool={}，runId={}", toolName, context.runId());
                return AgentToolResult.failed("工具预校验失败，请稍后重试", "工具预校验结果为空");
            }
            return result;
        } catch (RuntimeException e) {
            log.error("Agent写工具预校验异常，tool={}，runId={}", toolName, context.runId(), e);
            return AgentToolResult.failed("工具预校验失败，请稍后重试", "工具预校验异常");
        }
    }

    /**
     * 派发一次工具调用。
     *
     * <p>
     * 派发前按 {@link AgentToolContext#operator()} 的角色做校验，角色不在允许集合内直接返回
     * {@code BLOCKED}，不执行工具；工具执行抛出非预期异常时捕获并转为 {@code FAILED}，
     * 不向调用方抛 500。未知工具同样返回 {@code FAILED} 可读结果。
     * </p>
     *
     * @param toolName  工具名，应为已通过校验的工具
     * @param context   工具执行上下文，不能为空
     * @param arguments 已校验并归一化的入参 JSON 对象
     * @return 工具执行结果，非 null
     */
    public AgentToolResult execute(String toolName, AgentToolContext context, JsonNode arguments) {
        Objects.requireNonNull(context, "工具执行上下文不能为空");
        AgentTool tool = toolName == null ? null : tools.get(toolName);
        if (tool == null) {
            return AgentToolResult.failed("未找到工具：" + toolName, "未知工具");
        }
        Role role = Role.from(context.operator().role());
        if (!tool.allowedRoles().contains(role)) {
            log.warn("Agent工具角色不足被拦截，tool={}，role={}，runId={}", toolName, role, context.runId());
            return AgentToolResult.blocked("当前角色无权使用工具 " + toolName, "角色权限不足");
        }
        try {
            AgentToolResult result = tool.execute(context, arguments);
            if (result == null) {
                log.error("Agent工具返回空结果，tool={}，runId={}", toolName, context.runId());
                return AgentToolResult.failed("工具执行失败", "工具执行结果为空");
            }
            return result;
        } catch (RuntimeException e) {
            log.error("Agent工具执行异常，tool={}，runId={}", toolName, context.runId(), e);
            return AgentToolResult.failed("工具执行失败", "工具执行异常");
        }
    }

    /**
     * 解析工具的参数 Schema；为空时按无参对象处理。
     *
     * @param tool 工具实现
     * @return 参数 Schema JSON 对象
     * @throws IllegalStateException Schema 不是合法 JSON 对象时抛出
     */
    private JsonNode parseSchema(AgentTool tool) {
        String schemaText = tool.parametersSchema();
        if (schemaText == null || schemaText.isBlank()) {
            return objectMapper.createObjectNode().put("type", "object");
        }
        try {
            JsonNode schema = objectMapper.readTree(schemaText);
            if (schema == null || !schema.isObject()) {
                throw new IllegalStateException("Agent 工具参数 Schema 不是 JSON 对象：" + tool.name());
            }
            return schema;
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Agent 工具参数 Schema 解析失败：" + tool.name(), e);
        }
    }

    /**
     * 删除入参中值为 JSON null 的字段，让可选字段的 null 等价于未传。
     *
     * @param arguments 归一化中的入参对象
     */
    private void removeNullFields(ObjectNode arguments) {
        List<String> nullFields = new ArrayList<>();
        arguments.fields().forEachRemaining(entry -> {
            if (entry.getValue() == null || entry.getValue().isNull()) {
                nullFields.add(entry.getKey());
            }
        });
        nullFields.forEach(arguments::remove);
    }

    /**
     * 校验必填字段是否齐全。
     *
     * @param schema     工具参数 Schema
     * @param arguments  归一化后的入参
     * @param errors     错误信息收集列表
     */
    private void validateRequired(JsonNode schema, ObjectNode arguments, List<String> errors) {
        JsonNode required = schema.get("required");
        if (required == null || !required.isArray()) {
            return;
        }
        for (JsonNode field : required) {
            String fieldName = field.asText();
            if (!arguments.has(fieldName)) {
                errors.add("缺少必填参数：" + fieldName);
            }
        }
    }

    /**
     * 按 Schema 中 properties 定义校验已传字段的类型与枚举取值。
     *
     * <p>
     * Schema 未声明的额外字段不做限制；属性未声明 {@code type} 时跳过类型校验。
     * </p>
     *
     * @param schema    工具参数 Schema
     * @param arguments 归一化后的入参
     * @param errors    错误信息收集列表
     */
    private void validateProperties(JsonNode schema, ObjectNode arguments, List<String> errors) {
        JsonNode properties = schema.get("properties");
        if (properties == null || !properties.isObject()) {
            return;
        }
        Iterator<Map.Entry<String, JsonNode>> fields = arguments.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            JsonNode propertySchema = properties.get(entry.getKey());
            if (propertySchema == null || !propertySchema.isObject()) {
                continue;
            }
            validateValue(entry.getKey(), entry.getValue(), propertySchema, errors);
        }
    }

    /**
     * 校验单个字段的类型与枚举取值。
     *
     * @param fieldName      字段名
     * @param value          字段值
     * @param propertySchema 字段的 Schema 定义
     * @param errors         错误信息收集列表
     */
    private void validateValue(String fieldName, JsonNode value, JsonNode propertySchema, List<String> errors) {
        JsonNode typeNode = propertySchema.get("type");
        if (typeNode != null && !matchesTypeNode(value, typeNode)) {
            errors.add("参数 " + fieldName + " 类型不符，应为 " + typeNode.asText());
            return;
        }
        JsonNode enumNode = propertySchema.get("enum");
        if (enumNode != null && enumNode.isArray() && !matchesEnum(value, enumNode)) {
            List<String> options = new ArrayList<>();
            enumNode.forEach(option -> options.add(option.asText()));
            errors.add("参数 " + fieldName + " 取值非法，可选值：" + String.join("/", options));
        }
    }

    /**
     * 判断字段值是否符合 Schema 声明的类型，支持单类型与类型数组两种写法。
     *
     * @param value    字段值
     * @param typeNode Schema 的 type 节点
     * @return true 表示类型匹配；未识别的类型名不做限制
     */
    private boolean matchesTypeNode(JsonNode value, JsonNode typeNode) {
        if (typeNode.isTextual()) {
            return matchesType(value, typeNode.asText());
        }
        if (typeNode.isArray()) {
            for (JsonNode type : typeNode) {
                if (type.isTextual() && matchesType(value, type.asText())) {
                    return true;
                }
            }
            return false;
        }
        return true;
    }

    /**
     * 判断 JSON 值是否匹配指定 JSON Schema 类型。
     *
     * @param value 字段值
     * @param type  JSON Schema 类型名
     * @return true 表示匹配；未知类型名按匹配处理，避免误伤扩展 Schema
     */
    private boolean matchesType(JsonNode value, String type) {
        return switch (type) {
            case "string" -> value.isTextual();
            case "number" -> value.isNumber();
            case "integer" -> value.isIntegralNumber();
            case "boolean" -> value.isBoolean();
            case "object" -> value.isObject();
            case "array" -> value.isArray();
            default -> true;
        };
    }

    /**
     * 判断字段值是否在 Schema 枚举允许范围内。
     *
     * @param value    字段值
     * @param enumNode Schema 的 enum 数组节点
     * @return true 表示命中允许值
     */
    private boolean matchesEnum(JsonNode value, JsonNode enumNode) {
        for (JsonNode option : enumNode) {
            if (option.isNumber() && value.isNumber()) {
                if (option.decimalValue().compareTo(value.decimalValue()) == 0) {
                    return true;
                }
            } else if (option.asText().equals(value.asText())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 参数校验与归一化结果。
     *
     * <p>
     * 合法时 {@code tool} 与 {@code arguments} 非空、{@code error} 为 null；
     * 非法时 {@code tool} 与 {@code arguments} 为 null、{@code error} 为可读校验错误。
     * </p>
     *
     * @param tool      命中的工具实现，非法时为 null
     * @param arguments 归一化后的入参对象，非法时为 null
     * @param error     可读校验错误，合法时为 null
     */
    public record ValidatedToolCall(AgentTool tool, ObjectNode arguments, String error) {

        /**
         * 构造合法结果。
         *
         * @param tool      命中的工具实现
         * @param arguments 归一化后的入参对象
         * @return 合法结果
         */
        public static ValidatedToolCall valid(AgentTool tool, ObjectNode arguments) {
            return new ValidatedToolCall(tool, arguments, null);
        }

        /**
         * 构造非法结果。
         *
         * @param error 可读校验错误
         * @return 非法结果
         */
        public static ValidatedToolCall invalid(String error) {
            return new ValidatedToolCall(null, null, error);
        }

        /**
         * 判断校验是否通过。
         *
         * @return true 表示校验通过
         */
        public boolean isValid() {
            return error == null;
        }
    }
}
