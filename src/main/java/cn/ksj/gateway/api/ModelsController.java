package cn.ksj.gateway.api;

import cn.ksj.gateway.error.GatewayException;
import cn.ksj.gateway.routing.ModelRouter;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** GET /v1/models：列出网关认识的全部虚拟模型名（OpenAI 列表格式），方便调用方做模型选择。 */
@RestController
public class ModelsController {

    private final ModelRouter router;
    private final ObjectMapper objectMapper;

    public ModelsController(ModelRouter router, ObjectMapper objectMapper) {
        this.router = router;
        this.objectMapper = objectMapper;
    }

    @GetMapping(value = "/v1/models", produces = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode models() {
        ObjectNode body = objectMapper.createObjectNode();
        body.put("object", "list");
        ArrayNode data = body.putArray("data");
        long now = System.currentTimeMillis() / 1000;
        for (String model : router.virtualModels()) {
            ObjectNode item = data.addObject();
            item.put("id", model);
            item.put("object", "model");
            item.put("created", now);
            item.put("owned_by", "gateway");
        }
        return body;
    }
}
