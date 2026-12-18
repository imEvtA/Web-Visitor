package io.webvisitor.mocktarget.api;

import io.webvisitor.mocktarget.state.FaultState;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Control endpoints for injecting deterministic faults during Stage 1 acceptance tests.
 */
@RestController
@RequestMapping("/admin")
public class AdminFaultController {

    private final FaultState faultState;

    public AdminFaultController(FaultState faultState) {
        this.faultState = faultState;
    }

    @PostMapping("/fault")
    public FaultState.Snapshot updateFault(@RequestBody(required = false) FaultState.FaultUpdateRequest request) {
        return faultState.applyFault(request);
    }

    @PostMapping("/reset")
    public FaultState.Snapshot reset() {
        return faultState.reset();
    }

    @GetMapping("/state")
    public FaultState.Snapshot currentState() {
        return faultState.snapshot();
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<MockTargetController.ErrorResponse> handleInvalidRequest(IllegalArgumentException ex) {
        String message = ex.getMessage() != null ? ex.getMessage() : "Invalid fault update request";
        return ResponseEntity.badRequest().body(new MockTargetController.ErrorResponse(message));
    }
}
