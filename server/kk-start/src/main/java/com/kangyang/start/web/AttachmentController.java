package com.kangyang.start.web;

import com.kangyang.core.audit.Audit;
import com.kangyang.core.auth.RequiresPerm;
import com.kangyang.core.web.ApiResult;
import com.kangyang.core.web.PageResult;
import com.kangyang.start.entity.Attachment;
import com.kangyang.start.service.AttachmentService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 附件组：只登记元数据，文件本体走对象存储（未接入）。 */
@RestController
@RequestMapping("/api/v1/attachments")
public class AttachmentController {

    private final AttachmentService attachmentService;

    public AttachmentController(AttachmentService attachmentService) {
        this.attachmentService = attachmentService;
    }

    @GetMapping
    @RequiresPerm("data.care.manage")
    @Audit(action = "attachment.list", module = "data", resourceType = "attachment", dedupeDaily = true)
    public ApiResult<PageResult<Attachment>> list(@RequestParam(defaultValue = "1") long page,
                                                 @RequestParam(defaultValue = "20") long size,
                                                 @RequestParam(required = false) String bizType,
                                                 @RequestParam(required = false) Long bizId) {
        return ApiResult.ok(attachmentService.list(page, size, bizType, bizId));
    }

    @PostMapping
    @RequiresPerm("data.care.manage")
    @Audit(action = "attachment.create", module = "data", resourceType = "attachment")
    public ApiResult<Attachment> create(@RequestBody AttachmentService.Cmd cmd) {
        return ApiResult.ok(attachmentService.create(cmd));
    }

    @DeleteMapping("/{id}")
    @RequiresPerm("data.care.manage")
    @Audit(action = "attachment.delete", module = "data", resourceType = "attachment")
    public ApiResult<Void> delete(@PathVariable long id) {
        attachmentService.delete(id);
        return ApiResult.ok();
    }
}
