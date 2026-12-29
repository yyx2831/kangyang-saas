package com.kangyang.start.web;

import com.kangyang.core.audit.Audit;
import com.kangyang.core.auth.RequiresPerm;
import com.kangyang.core.idem.Idempotent;
import com.kangyang.core.web.ApiResult;
import com.kangyang.start.entity.ConsentRecord;
import com.kangyang.start.service.ConsentService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 敏感信息单独同意台账。撤销走 POST /{id}/revoke，只写 revoked_at，不删行。 */
@RestController
@RequestMapping("/api/v1/consents")
public class ConsentController {

    private final ConsentService consentService;

    public ConsentController(ConsentService consentService) {
        this.consentService = consentService;
    }

    @GetMapping
    @RequiresPerm("data.consent.manage")
    @Audit(action = "consent.list", module = "data", resourceType = "consent_record", dedupeDaily = true)
    public ApiResult<List<ConsentRecord>> list(@RequestParam(required = false) Long elderId,
                                               @RequestParam(required = false) String subjectType,
                                               @RequestParam(required = false) String consentType) {
        return ApiResult.ok(consentService.list(elderId, subjectType, consentType));
    }

    @PostMapping
    @RequiresPerm("data.consent.manage")
    @Idempotent(bizType = "consent.create", ttlSeconds = 120)
    @Audit(action = "consent.create", module = "data", resourceType = "consent_record")
    public ApiResult<ConsentRecord> create(@RequestBody ConsentService.Cmd cmd) {
        return ApiResult.ok(consentService.create(cmd));
    }

    @PostMapping("/{id}/revoke")
    @RequiresPerm("data.consent.manage")
    @Audit(action = "consent.revoke", module = "data", resourceType = "consent_record")
    public ApiResult<ConsentRecord> revoke(@PathVariable long id) {
        return ApiResult.ok(consentService.revoke(id));
    }
}
