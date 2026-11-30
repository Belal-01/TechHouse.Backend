package com.techhouse.finance.web;

import com.techhouse.finance.application.WorkPartnerService;
import com.techhouse.identity.config.CurrentStore;
import com.techhouse.shared.web.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/admin/finance/partners/{id}/work")
@RequiredArgsConstructor
public class WorkPartnerController {
    private final WorkPartnerService service;

    public record ApprovalRequest(@NotNull LocalDate through, @NotBlank @Size(max = 64) String token) {}
    public record PaymentRequest(@NotNull UUID requestId, @NotNull LocalDate date,
                                 @NotNull @Positive @Digits(integer = 15, fraction = 4) BigDecimal amount,
                                 @NotNull @Pattern(regexp = "USD|SYP") String currency,
                                 UUID accountId, @Size(max = 500) String note) {}

    @GetMapping
    public ApiResponse<WorkPartnerService.Statement> statement(@CurrentStore UUID store, @PathVariable UUID id) {
        return ApiResponse.ok(service.statement(store, id));
    }

    @GetMapping("/preview")
    public ApiResponse<WorkPartnerService.Preview> preview(@CurrentStore UUID store, @PathVariable UUID id,
                                                          @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate through) {
        return ApiResponse.ok(service.preview(store, id, through));
    }

    @PostMapping("/approve")
    public ApiResponse<Void> approve(@CurrentStore UUID store, @PathVariable UUID id, @Valid @RequestBody ApprovalRequest request) {
        service.approve(store, id, request.through(), request.token());
        return ApiResponse.ok(null);
    }

    @PostMapping("/withdraw")
    public ApiResponse<Void> withdraw(@CurrentStore UUID store, @PathVariable UUID id, @Valid @RequestBody PaymentRequest request) {
        service.pay(store, id, request.requestId(), false, request.date(), request.amount(), request.currency(),
                request.accountId(), request.note());
        return ApiResponse.ok(null);
    }

    @PostMapping("/offset")
    public ApiResponse<Void> offset(@CurrentStore UUID store, @PathVariable UUID id, @Valid @RequestBody PaymentRequest request) {
        service.pay(store, id, request.requestId(), true, request.date(), request.amount(), request.currency(), null, request.note());
        return ApiResponse.ok(null);
    }
}
