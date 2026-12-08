package com.myzhgjb.inventory.api;

import com.myzhgjb.inventory.engine.ReconcileEngine;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 库存对账工作台接口。
 */
@RestController
@RequestMapping("/api")
public class ReconcileController {

    private final ReconcileEngine engine;

    public ReconcileController(ReconcileEngine engine) {
        this.engine = engine;
    }

    @GetMapping("/dashboard")
    public Map<String, Object> dashboard() {
        return engine.dashboard();
    }

    @GetMapping("/tasks")
    public List<Map<String, Object>> tasks() {
        return engine.listViews();
    }

    @GetMapping("/tasks/{id}")
    public Map<String, Object> detail(@PathVariable String id) {
        return engine.detail(id);
    }

    public record CreateRequest(String name, String storeName, String period,
                                Integer delayMs, String failSource) {
    }

    @PostMapping("/tasks")
    public Map<String, Object> create(@RequestBody(required = false) CreateRequest req) {
        CreateRequest r = req == null ? new CreateRequest(null, null, null, null, null) : req;
        var t = engine.createTask(r.name(), r.storeName(), r.period(),
                r.delayMs() == null ? 0 : r.delayMs(), r.failSource());
        return Map.of("task", t.toView());
    }

    @PostMapping("/tasks/{id}/collect")
    public Map<String, Object> collect(@PathVariable String id) {
        return Map.of("task", engine.collect(id).toView());
    }

    @PostMapping("/tasks/{id}/diff")
    public Map<String, Object> diff(@PathVariable String id) {
        return Map.of("task", engine.diff(id).toView());
    }

    @PostMapping("/tasks/{id}/auto-writeoff")
    public Map<String, Object> autoWriteOff(@PathVariable String id) {
        return engine.autoWriteOff(id);
    }

    public record DecideRequest(String action, String operator, String note) {
    }

    @PostMapping("/tasks/{taskId}/diffs/{diffId}/decide")
    public Map<String, Object> decide(@PathVariable String taskId, @PathVariable String diffId,
                                      @RequestBody(required = false) DecideRequest req) {
        DecideRequest r = req == null ? new DecideRequest("ACCEPT", "财务主管", null) : req;
        return engine.decide(taskId, diffId,
                r.action() == null ? "ACCEPT" : r.action(),
                r.operator(), r.note());
    }

    @PostMapping("/tasks/{id}/crash")
    public Map<String, Object> crash(@PathVariable String id) {
        return engine.simulateCrash(id);
    }

    @PostMapping("/tasks/{id}/resume")
    public Map<String, Object> resume(@PathVariable String id) {
        return Map.of("task", engine.resume(id).toView());
    }

    @PostMapping("/seed")
    public Map<String, Object> seed() {
        return engine.seedDemo();
    }

    @PostMapping("/reset")
    public Map<String, Object> reset() {
        engine.resetAll();
        return Map.of("ok", true, "message", "演示数据已重置");
    }

    @ExceptionHandler
    public ResponseEntity<Map<String, Object>> handle(Exception e) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", e.getClass().getSimpleName());
        body.put("message", e.getMessage());
        return ResponseEntity.badRequest().body(body);
    }
}
