package cn.zj.ontology.mcp;

import cn.zj.ontology.runtime.action.ActionGateway;
import cn.zj.ontology.runtime.function.FunctionEngine;
import cn.zj.ontology.runtime.query.AuthorizedObjectService;
import cn.zj.ontology.runtime.query.RelationQueryService;
import cn.zj.ontology.runtime.security.Actor;
import cn.zj.ontology.runtime.security.ForbiddenException;
import cn.zj.ontology.runtime.security.PermissionService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 由元模型生成工具集：
 * <ul>
 *   <li>每个对象类型 → query_xxx / get_xxx</li>
 *   <li>每条关系 → related_xxx（正反双向）</li>
 *   <li>每个已发布函数 → fn_xxx</li>
 *   <li>每个已发布动作（补偿动作除外）→ action_xxx</li>
 * </ul>
 * Agent 新增能力不需要改 Java，只要本体发布新版本。
 */
@Service
public class OntologyToolRegistry {

    private final JdbcTemplate jdbc;
    private final AuthorizedObjectService objects;
    private final RelationQueryService relations;
    private final PermissionService permissions;
    private final FunctionEngine functions;
    private final ActionGateway actions;
    private final ObjectMapper json = JsonMapper.builder().build();

    public OntologyToolRegistry(JdbcTemplate jdbc, AuthorizedObjectService objects,
                                RelationQueryService relations, PermissionService permissions,
                                FunctionEngine functions, ActionGateway actions) {
        this.jdbc = jdbc;
        this.objects = objects;
        this.relations = relations;
        this.permissions = permissions;
        this.functions = functions;
        this.actions = actions;
    }

    public List<ToolDefinition> tools(String domain) {
        List<ToolDefinition> tools = new ArrayList<>();

        record ObjectType(String code, String name) {
        }
        List<ObjectType> objectTypes = jdbc.query("""
                        select ot.code, ot.name from ont_meta.object_type ot
                        join ont_meta.domain d on d.id = ot.domain_id
                        join ont_meta.object_type_version v
                             on v.object_type_id = ot.id and v.status = 'PUBLISHED'
                        where d.code = ? order by ot.code
                        """,
                (rs, i) -> new ObjectType(rs.getString(1), rs.getString(2)), domain);

        Map<String, List<PropertyRow>> propertiesByType = loadProperties(domain);

        for (ObjectType type : objectTypes) {
            List<PropertyRow> properties = propertiesByType.getOrDefault(type.code(), List.of());
            tools.add(queryTool(domain, type.code(), type.name(), properties));
            tools.add(getTool(domain, type.code(), type.name()));
        }

        tools.addAll(relationTools(domain));

        record FunctionRow(String code, String name, String description, String inputSchema) {
        }
        List<FunctionRow> functionRows = jdbc.query("""
                        select f.code, f.name, f.description, f.input_schema::text
                        from ont_meta.function_def f
                        join ont_meta.domain d on d.id = f.domain_id
                        where d.code = ? and f.status = 'PUBLISHED' order by f.code
                        """,
                (rs, i) -> new FunctionRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)),
                domain);

        for (FunctionRow f : functionRows) {
            String toolName = "fn_" + snake(f.code());
            tools.add(new ToolDefinition(toolName,
                    "只读计算：" + f.name() + (f.description() == null ? "" : "。" + f.description()),
                    parse(f.inputSchema()),
                    (args, actor) -> functions.invoke(domain, f.code(), args)));
        }

        record ActionRow(String code, String name, String description, String paramSchema) {
        }
        List<ActionRow> actionRows = jdbc.query("""
                        select a.code, a.name, a.description, a.param_schema::text
                        from ont_meta.action_def a
                        join ont_meta.domain d on d.id = a.domain_id
                        where d.code = ? and a.status = 'PUBLISHED' order by a.code
                        """,
                (rs, i) -> new ActionRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)),
                domain);

        Set<String> compensationCodes = jdbc.queryForList("""
                select compensate_action_code from ont_meta.action_def
                where compensate_action_code is not null
                """, String.class).stream().collect(Collectors.toSet());

        for (ActionRow a : actionRows) {
            if (compensationCodes.contains(a.code())) {
                continue; // 补偿动作只由网关回滚时调用，不暴露给 Agent
            }
            Map<String, Object> schema = mergeActionSchema(parse(a.paramSchema()));
            tools.add(new ToolDefinition("action_" + snake(a.code()),
                    "提议动作：" + a.name() + (a.description() == null ? "" : "。" + a.description())
                            + "。只提议不执行，需人工或主管审批。",
                    schema,
                    (args, actor) -> {
                        String targetId = String.valueOf(args.get("targetId"));
                        Map<String, Object> params = new LinkedHashMap<>(args);
                        params.remove("targetId");
                        return actions.propose(actor, domain, a.code(), targetId, params);
                    }));
        }

        return tools;
    }

    // ------------------------------------------------------------------ tools

    private ToolDefinition queryTool(String domain, String code, String name,
                                     List<PropertyRow> properties) {
        Map<String, Object> filterProperties = new LinkedHashMap<>();
        List<String> propertyCodes = new ArrayList<>();
        for (PropertyRow property : properties) {
            propertyCodes.add(property.code());
            filterProperties.put(property.code(), propertySchema(property));
        }

        Map<String, Object> filtersSchema = new LinkedHashMap<>();
        filtersSchema.put("type", "object");
        filtersSchema.put("description", "按属性等值过滤，属性名见 properties");
        filtersSchema.put("properties", filterProperties);
        filtersSchema.put("additionalProperties", false);

        Map<String, Object> schemaProperties = new LinkedHashMap<>();
        schemaProperties.put("filters", filtersSchema);
        schemaProperties.put("fields", Map.of("type", "string",
                "description", "逗号分隔的属性列表，可选值：" + String.join(", ", propertyCodes)));
        schemaProperties.put("limit", Map.of("type", "integer", "description", "最多返回条数，默认 20"));

        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", schemaProperties);

        return new ToolDefinition("query_" + snake(code),
                "查询" + name + "列表。可按属性过滤；只返回当前调用者有权看到的数据。",
                schema,
                (args, actor) -> {
                    Map<String, String> filterValues = new LinkedHashMap<>();
                    if (args.get("filters") instanceof Map<?, ?> raw) {
                        raw.forEach((k, v) -> filterValues.put(String.valueOf(k), String.valueOf(v)));
                    }
                    Integer limit = args.get("limit") instanceof Number n ? n.intValue() : 20;
                    String fields = args.get("fields") == null ? null : String.valueOf(args.get("fields"));
                    return objects.list(actor, domain, code, filterValues, fields, limit, 0);
                });
    }

    private ToolDefinition getTool(String domain, String code, String name) {
        Map<String, Object> schema = Map.of(
                "type", "object",
                "required", List.of("id"),
                "properties", Map.of("id", Map.of("type", "string", "description", name + "主键")));
        return new ToolDefinition("get_" + snake(code),
                "按主键查询单个" + name + "。",
                schema,
                (args, actor) -> objects.get(actor, domain, code, String.valueOf(args.get("id"))));
    }

    private List<ToolDefinition> relationTools(String domain) {
        record RelationRow(String code, String name, String fromCode, String toCode, String cardinality) {
        }
        List<RelationRow> rows = jdbc.query("""
                        select r.code, r.name, rf.code, rt.code, r.cardinality
                        from ont_meta.relation_def r
                        join ont_meta.domain d on d.id = r.domain_id
                        join ont_meta.object_type rf on rf.id = r.from_object_type_id
                        join ont_meta.object_type rt on rt.id = r.to_object_type_id
                        where d.code = ? order by r.code
                        """,
                (rs, i) -> new RelationRow(rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getString(4), rs.getString(5)),
                domain);

        List<ToolDefinition> tools = new ArrayList<>();
        for (RelationRow relation : rows) {
            Map<String, Object> schema = new LinkedHashMap<>();
            schema.put("type", "object");
            schema.put("required", List.of("startType", "id"));
            Map<String, Object> properties = new LinkedHashMap<>();
            properties.put("startType", Map.of(
                    "type", "string",
                    "enum", List.of(relation.fromCode(), relation.toCode()),
                    "description", "从哪一端出发：" + relation.fromCode() + " ↔ " + relation.toCode()));
            properties.put("id", Map.of("type", "string", "description", "起始对象主键"));
            properties.put("limit", Map.of("type", "integer", "description", "最多返回条数，默认 50"));
            schema.put("properties", properties);

            String description = "按关系「" + relation.name() + "」遍历 " + relation.fromCode()
                    + " ↔ " + relation.toCode() + "（" + relation.cardinality()
                    + "）。正反方向自动判定，只返回有权读取的数据。";

            tools.add(new ToolDefinition("related_" + snake(relation.code()),
                    description, schema,
                    (args, actor) -> {
                        String startType = String.valueOf(args.get("startType"));
                        PermissionService.Decision decision =
                                permissions.check(domain, actor, startType, "READ");
                        if (!decision.allowed()) {
                            throw new ForbiddenException("无权读取 " + startType + "：" + decision.reason());
                        }
                        Integer limit = args.get("limit") instanceof Number n ? n.intValue() : 50;
                        return relations.traverse(domain, startType,
                                String.valueOf(args.get("id")), relation.code(), limit);
                    }));
        }
        return tools;
    }

    // ------------------------------------------------------------------ schema

    /** 把属性定义（类型、枚举、描述）编译成 JSON Schema，让模型看得见值域。 */
    private Map<String, Object> propertySchema(PropertyRow property) {
        String jsonType = switch (property.dataType().toUpperCase()) {
            case "INT", "LONG" -> "integer";
            case "DECIMAL" -> "number";
            case "BOOLEAN" -> "boolean";
            case "JSON" -> "object";
            default -> "string";
        };
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", jsonType);

        Map<String, Object> typeConfig = parse(property.typeConfig());
        if (typeConfig.get("enum") instanceof List<?> values && !values.isEmpty()) {
            schema.put("enum", values);
        }
        String description = property.name()
                + (property.description() == null || property.description().isBlank()
                ? "" : "：" + property.description());
        schema.put("description", description);
        return schema;
    }

    private Map<String, List<PropertyRow>> loadProperties(String domain) {
        Map<String, List<PropertyRow>> byType = new LinkedHashMap<>();
        jdbc.query("""
                        select ot.code, p.code, p.name, p.data_type, p.type_config::text, p.description
                        from ont_meta.object_type ot
                        join ont_meta.domain d on d.id = ot.domain_id
                        join ont_meta.object_type_version v
                             on v.object_type_id = ot.id and v.status = 'PUBLISHED'
                        join ont_meta.property_def p on p.object_type_version_id = v.id
                        where d.code = ?
                        order by ot.code, p.sort_order, p.code
                        """,
                rs -> {
                    String typeCode = rs.getString(1);
                    byType.computeIfAbsent(typeCode, k -> new ArrayList<>())
                            .add(new PropertyRow(rs.getString(2), rs.getString(3), rs.getString(4),
                                    rs.getString(5), rs.getString(6)));
                },
                domain);
        return byType;
    }

    /** 动作工具把 targetId 和参数平铺成一个 schema，Agent 一次填完。 */
    @SuppressWarnings("unchecked")
    private Map<String, Object> mergeActionSchema(Map<String, Object> paramSchema) {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("targetId", Map.of("type", "string", "description", "动作作用对象的主键"));
        if (paramSchema.get("properties") instanceof Map<?, ?> params) {
            params.forEach((k, v) -> properties.put(String.valueOf(k), v));
        }
        List<String> required = new ArrayList<>();
        required.add("targetId");
        if (paramSchema.get("required") instanceof List<?> rawRequired) {
            rawRequired.forEach(r -> required.add(String.valueOf(r)));
        }
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("required", required);
        schema.put("properties", properties);
        return schema;
    }

    private String snake(String camel) {
        StringBuilder sb = new StringBuilder();
        for (char c : camel.toCharArray()) {
            if (Character.isUpperCase(c)) {
                if (!sb.isEmpty()) {
                    sb.append('_');
                }
                sb.append(Character.toLowerCase(c));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parse(String text) {
        return text == null || text.isBlank() ? Map.of() : json.readValue(text, Map.class);
    }

    private record PropertyRow(String code, String name, String dataType, String typeConfig,
                               String description) {
    }
}
