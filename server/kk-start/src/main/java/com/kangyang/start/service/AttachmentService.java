package com.kangyang.start.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.kangyang.core.exception.BizException;
import com.kangyang.core.tenant.TenantContext;
import com.kangyang.core.web.ErrorCode;
import com.kangyang.core.web.PageResult;
import com.kangyang.start.entity.Attachment;
import com.kangyang.start.mapper.AttachmentMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 附件元数据。PoC 阶段只登记 file_path（对象存储和上传通道接入后再补），
 * 不做文件本体校验，所以 biz_id 的合法性交给调用方（记录/评估创建时各自校验）。
 */
@Service
public class AttachmentService {

    private final AttachmentMapper mapper;

    public AttachmentService(AttachmentMapper mapper) {
        this.mapper = mapper;
    }

    public PageResult<Attachment> list(long page, long size, String bizType, Long bizId) {
        long p = Math.max(page, 1);
        long s = Math.min(Math.max(size, 1), 200);
        LambdaQueryWrapper<Attachment> w = new LambdaQueryWrapper<>();
        if (bizType != null && !bizType.isBlank()) {
            w.eq(Attachment::getBizType, bizType.trim());
        }
        if (bizId != null && bizId > 0) {
            w.eq(Attachment::getBizId, bizId);
        }
        w.orderByDesc(Attachment::getCreatedAt).orderByDesc(Attachment::getId);
        Page<Attachment> req = new Page<>(p, s);
        mapper.selectPage(req, w);
        return new PageResult<>(req.getTotal(), p, s, req.getRecords());
    }

    @Transactional
    public Attachment create(Cmd cmd) {
        if (cmd.bizType() == null || cmd.bizType().isBlank()) {
            throw new BizException(ErrorCode.PARAM_INVALID, "bizType 不能为空");
        }
        if (cmd.fileName() == null || cmd.fileName().isBlank()) {
            throw new BizException(ErrorCode.PARAM_INVALID, "fileName 不能为空");
        }
        if (cmd.filePath() == null || cmd.filePath().isBlank()) {
            throw new BizException(ErrorCode.PARAM_INVALID, "filePath 不能为空（对象存储地址或相对路径）");
        }
        Attachment a = new Attachment();
        a.setTenantId(TenantContext.requireTenantId());
        a.setBizType(cmd.bizType().trim());
        a.setBizId(cmd.bizId());
        a.setFileName(cmd.fileName().trim());
        a.setFilePath(cmd.filePath().trim());
        a.setMime(cmd.mime());
        a.setSizeBytes(cmd.sizeBytes());
        a.setUploaderId(TenantContext.currentUserIdOrZero());
        mapper.insert(a);
        return a;
    }

    @Transactional
    public void delete(long id) {
        Attachment a = mapper.selectById(id);
        if (a == null || a.getDeletedAt() != null) {
            throw new BizException(ErrorCode.NOT_FOUND, "附件不存在");
        }
        mapper.deleteById(id);
    }

    public record Cmd(String bizType, Long bizId, String fileName, String filePath,
                      String mime, Long sizeBytes) {
    }
}
