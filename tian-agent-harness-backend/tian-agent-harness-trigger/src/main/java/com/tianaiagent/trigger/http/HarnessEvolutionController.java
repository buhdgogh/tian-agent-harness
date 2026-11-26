package com.tianaiagent.trigger.http;

import com.tianaiagent.domain.agent.model.entity.HarnessRevisionEntity.State;
import com.tianaiagent.domain.agent.service.IHarnessEvolutionService;
import com.tianaiagent.domain.task.model.aggregate.TaskRecord;
import com.tianaiagent.trigger.security.RequestIdentity;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.util.Map;

@RestController
@RequestMapping("/ai/harness")
public class HarnessEvolutionController {
    private final IHarnessEvolutionService evolution;
    public HarnessEvolutionController(IHarnessEvolutionService evolution) { this.evolution = evolution; }

    @GetMapping public State current(@RequestAttribute(RequestIdentity.ATTRIBUTE) RequestIdentity identity) {
        return evolution.current(identity.ownerId());
    }

    @PostMapping("/evolve") @ResponseStatus(HttpStatus.ACCEPTED)
    public TaskRecord evolve(@RequestBody EvolutionRequest request,
                            @RequestAttribute(RequestIdentity.ATTRIBUTE) RequestIdentity identity) {
        return evolution.evolve(identity.ownerId(), request.objective(), request.modelProviderId());
    }

    @PostMapping("/rollback/{revisionId}")
    public State rollback(@PathVariable String revisionId, @RequestAttribute(RequestIdentity.ATTRIBUTE) RequestIdentity identity) {
        return evolution.rollback(identity.ownerId(), revisionId);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<Map<String, String>> invalid(IllegalArgumentException error) {
        return ResponseEntity.badRequest().body(Map.of("message", error.getMessage()));
    }

    public record EvolutionRequest(String objective, String modelProviderId) {}
}
