package com.tianaiagent.trigger.http;

import com.tianaiagent.domain.conversation.model.valobj.SessionAttachment;
import com.tianaiagent.domain.conversation.service.ConversationScope;
import com.tianaiagent.domain.conversation.service.SessionAttachmentService;
import com.tianaiagent.domain.knowledge.model.entity.KnowledgeSpace;
import com.tianaiagent.trigger.security.RequestIdentity;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/ai/sessions/{chatId}/attachments")
public class SessionAttachmentController {
    private final SessionAttachmentService attachments;
    @jakarta.annotation.Resource private com.tianaiagent.domain.conversation.adapter.port.ConversationMemoryRegistry memoryRegistry;
    public SessionAttachmentController(SessionAttachmentService attachments) { this.attachments = attachments; }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.ACCEPTED)
    public SessionAttachment upload(@PathVariable String chatId, @RequestParam("file") MultipartFile file,
            @RequestParam(required = false) String spaceId, @RequestParam(defaultValue = "true") boolean workspace,
            @RequestParam(defaultValue = "agent") String type,
            @RequestAttribute(RequestIdentity.ATTRIBUTE) RequestIdentity identity) throws IOException {
        String conversation = scope(identity, chatId, spaceId, workspace);
        try (var input = file.getInputStream()) {
            var attachment = attachments.upload(conversation, file.getOriginalFilename(), input, identity.ownerId());
            if (memoryRegistry != null) memoryRegistry.touch(switch (type) {
                case "rag" -> com.tianaiagent.domain.conversation.adapter.port.ConversationMemoryRegistry.MEDICAL_RAG;
                case "medical" -> com.tianaiagent.domain.conversation.adapter.port.ConversationMemoryRegistry.MEDICAL_ADVISOR;
                default -> com.tianaiagent.domain.conversation.adapter.port.ConversationMemoryRegistry.MEDICAL_AGENT;
            }, conversation);
            return attachment;
        }
    }
    @GetMapping public List<SessionAttachment> list(@PathVariable String chatId,
            @RequestParam(required = false) String spaceId, @RequestParam(defaultValue = "true") boolean workspace,
            @RequestAttribute(RequestIdentity.ATTRIBUTE) RequestIdentity identity) {
        return attachments.list(scope(identity, chatId, spaceId, workspace));
    }
    @GetMapping("/{id}") public ResponseEntity<byte[]> download(@PathVariable String chatId, @PathVariable String id,
            @RequestParam(required = false) String spaceId, @RequestParam(defaultValue = "true") boolean workspace,
            @RequestAttribute(RequestIdentity.ATTRIBUTE) RequestIdentity identity) {
        String conversation = scope(identity, chatId, spaceId, workspace);
        var attachment = attachments.require(conversation, id);
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(attachment.fileName(), StandardCharsets.UTF_8).build().toString())
                .header(HttpHeaders.CACHE_CONTROL, "no-store").header("X-Content-Type-Options", "nosniff")
                .body(attachments.original(conversation, id));
    }
    @DeleteMapping("/{id}") @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable String chatId, @PathVariable String id,
            @RequestParam(required = false) String spaceId, @RequestParam(defaultValue = "true") boolean workspace,
            @RequestAttribute(RequestIdentity.ATTRIBUTE) RequestIdentity identity) {
        attachments.delete(scope(identity, chatId, spaceId, workspace), id);
    }
    private static String scope(RequestIdentity identity, String chatId, String spaceId, boolean workspace) {
        String space = KnowledgeSpace.optionalId(spaceId);
        return ConversationScope.storageId(identity.ownerId(), chatId, workspace ? ConversationScope.workspaceScope(space) : space);
    }
    @ExceptionHandler(SessionAttachmentService.AttachmentNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND) public Map<String, String> missing() { return Map.of("message", "附件不存在"); }
    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST) public Map<String, String> invalid(IllegalArgumentException error) {
        return Map.of("message", error.getMessage());
    }
}
