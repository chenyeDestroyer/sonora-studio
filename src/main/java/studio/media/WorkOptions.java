package studio.media;

import java.io.IOException;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.Set;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

final class WorkOptions {
    private static final ObjectMapper JSON = new ObjectMapper().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    private static final Set<String> IMAGE_KEYS = Set.of("model", "aspect", "steps", "seed", "posterTitle", "posterDetails");
    private static final Set<String> AUDIO_KEYS = Set.of("model", "speed", "seed");
    private static final Set<String> ASPECTS = Set.of("1:1", "4:3", "3:4");
    private static final BigDecimal MIN_SPEED = new BigDecimal("0.8");
    private static final BigDecimal MAX_SPEED = new BigDecimal("1.2");

    private WorkOptions() {}

    // Read the original decimal so rounding cannot turn an invalid speed into a valid tenth.
    static final class InputReader extends JsonDeserializer<JsonNode> {
        @Override public JsonNode deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            return JSON.readTree(parser);
        }
        @Override public JsonNode getNullValue(DeserializationContext context) { return NullNode.instance; }
        @Override public Object getAbsentValue(DeserializationContext context) { return null; }
    }

    static ObjectNode normalize(String kind, JsonNode input) {
        if (input == null) input = JSON.createObjectNode();
        if (!input.isObject()) throw invalid("options 必须是对象");
        boolean image = "IMAGE".equals(kind);
        var allowed = image ? IMAGE_KEYS : AUDIO_KEYS;
        var fields = input.fieldNames();
        while (fields.hasNext()) {
            String key = fields.next();
            if (!allowed.contains(key)) throw invalid("当前作品类型不支持参数 " + key);
        }
        ObjectNode options = JSON.createObjectNode();
        boolean remote = input.has("model");
        if (remote) {
            String model = input.path("model").textValue();
            if (model == null || !model.matches("[A-Za-z0-9][A-Za-z0-9._:/-]{0,127}")) throw invalid("模型名称无效");
            if (input.has("steps") || input.has("seed")) throw invalid("API 模型不支持本地步数和随机种子");
            options.put("model", model);
        }
        if (image) {
            JsonNode aspect = input.get("aspect");
            if (aspect != null && (!aspect.isTextual() || !ASPECTS.contains(aspect.textValue()))) {
                throw invalid("aspect 必须是 1:1、4:3 或 3:4");
            }
            options.put("aspect", aspect == null ? "1:1" : aspect.textValue());
            if (!remote) options.put("steps", input.has("steps") ? integer(input.get("steps"), "steps", 1, 4) : 2);
            if (input.has("posterTitle") || input.has("posterDetails")) {
                String title = input.path("posterTitle").textValue();
                String details = input.path("posterDetails").textValue();
                CampaignStore.checkText(title, 32, false);
                CampaignStore.checkText(details, 80, true);
                options.put("posterTitle", title).put("posterDetails", details);
            }
        } else {
            JsonNode speed = input.get("speed");
            if (speed != null && !speed.isNumber()) throw invalid("speed 必须为数字");
            BigDecimal value = speed == null ? BigDecimal.ONE : speed.decimalValue();
            if (value.compareTo(MIN_SPEED) < 0 || value.compareTo(MAX_SPEED) > 0 ||
                    value.stripTrailingZeros().scale() > 1) {
                throw invalid("speed 必须在 0.8 到 1.2 之间，步长为 0.1");
            }
            options.put("speed", value.setScale(1));
        }
        if (input.has("seed")) options.put("seed", integer(input.get("seed"), "seed", 0, Integer.MAX_VALUE));
        return options;
    }

    static ObjectNode stored(String kind, String json) throws SQLException {
        try {
            return normalize(kind, json == null ? null : JSON.readTree(json));
        } catch (JsonProcessingException | ResponseStatusException e) {
            throw new SQLException("Invalid stored work options", e);
        }
    }

    private static int integer(JsonNode node, String name, int min, int max) {
        if (!node.isIntegralNumber() || !node.canConvertToInt() || node.intValue() < min || node.intValue() > max) {
            throw invalid(name + " 必须是 " + min + " 到 " + max + " 之间的整数");
        }
        return node.intValue();
    }

    private static ResponseStatusException invalid(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
