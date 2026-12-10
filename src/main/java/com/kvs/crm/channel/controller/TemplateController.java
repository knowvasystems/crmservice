package com.kvs.crm.channel.controller;

import com.kvs.crm.auth.service.UserDirectory.UserRef;
import com.kvs.crm.channel.service.MetaCallException;
import com.kvs.crm.channel.service.MetaError;
import com.kvs.crm.channel.service.TemplateBindings;
import com.kvs.crm.channel.service.TemplateService;
import com.kvs.crm.channel.service.TemplateService.Template;
import com.kvs.crm.channel.service.TemplateService.TemplateRequest;
import com.kvs.crm.web.CurrentUser;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** WhatsApp message templates (docs/plans/14-whatsapp-templates.md). Managers read; admins write, submit and delete. */
@RestController
@RequestMapping("/api/v1/channel/templates")
public class TemplateController {

    public record EnabledBody(boolean enabled) {
    }

    public record SyncResult(int seen) {
    }

    public record VariablesBody(List<TemplateService.Variable> variables) {
    }

    /** The template name for one system message. A blank name puts the default back. */
    public record BindingBody(String purpose, String templateName) {
    }

    private final TemplateService templates;
    private final TemplateBindings bindings;
    private final CurrentUser currentUser;

    public TemplateController(TemplateService templates, TemplateBindings bindings, CurrentUser currentUser) {
        this.templates = templates;
        this.bindings = bindings;
        this.currentUser = currentUser;
    }

    @GetMapping
    public List<Template> list(Principal principal) {
        return templates.list(currentUser.require(principal));
    }

    /** Which template each system message (booking, password recovery, call consent, missed call) uses, for this tenant. Managers read. */
    /** What reps can send (the rep Templates page, read only). Any signed-in user. */
    @GetMapping("/available")
    public List<TemplateService.Available> available(Principal principal) {
        return templates.available(currentUser.require(principal));
    }

    @GetMapping("/bindings")
    public List<TemplateBindings.Binding> bindings(Principal principal) {
        return bindings.list(currentUser.require(principal));
    }

    /** Binds a template name to a system message for this tenant. Admins only. */
    @PutMapping("/bindings")
    public TemplateBindings.Binding saveBinding(@RequestBody BindingBody body, Principal principal) {
        return bindings.save(currentUser.require(principal), body.purpose(), body.templateName());
    }

    @PostMapping
    public Template create(@RequestBody TemplateRequest body, Principal principal) {
        return templates.save(currentUser.require(principal), null, body);
    }

    @PutMapping("/{id}")
    public Template update(@PathVariable UUID id, @RequestBody TemplateRequest body, Principal principal) {
        return templates.save(currentUser.require(principal), id, body);
    }

    @PostMapping("/{id}/submit")
    public Template submit(@PathVariable UUID id, Principal principal) {
        return templates.submit(currentUser.require(principal), id);
    }

    @PostMapping("/sync")
    public SyncResult sync(Principal principal) {
        UserRef caller = currentUser.require(principal);
        // Reading Meta is a manager's job, so the check comes first; the sync itself is the same for both
        templates.list(caller);
        return new SyncResult(templates.syncTenant());
    }

    /** Sets where an approved template's {{n}} variables come from (plan 14). Meta's text is not changed. */
    @PutMapping("/{id}/variables")
    public Template variables(@PathVariable UUID id, @RequestBody VariablesBody body, Principal principal) {
        return templates.setVariables(currentUser.require(principal), id, body.variables() == null ? List.of() : body.variables());
    }

    @PutMapping("/{id}/enabled")
    public Template enabled(@PathVariable UUID id, @RequestBody EnabledBody body, Principal principal) {
        return templates.enable(currentUser.require(principal), id, body.enabled());
    }

    /** The header picture of an image-header template: a JPG or PNG of up to 5 MB, as multipart "file" (plan 14) */
    @PostMapping(value = "/{id}/image", consumes = org.springframework.http.MediaType.MULTIPART_FORM_DATA_VALUE)
    public Template setImage(@PathVariable UUID id, @org.springframework.web.bind.annotation.RequestParam("file")
                             org.springframework.web.multipart.MultipartFile file, Principal principal) throws java.io.IOException {
        return templates.setImage(currentUser.require(principal), id, file.getOriginalFilename(), file.getBytes());
    }

    @DeleteMapping("/{id}/image")
    public Template removeImage(@PathVariable UUID id, Principal principal) {
        return templates.removeImage(currentUser.require(principal), id);
    }

    /** The picture itself, for the editor's preview (read with the bearer token, so it is not a plain img link) */
    @GetMapping("/{id}/image")
    public ResponseEntity<byte[]> image(@PathVariable UUID id, Principal principal) {
        var image = templates.image(currentUser.require(principal), id);
        return ResponseEntity.ok()
                .contentType(org.springframework.http.MediaType.parseMediaType(image.contentType()))
                .header("Cache-Control", "private, no-store")
                .body(image.bytes());
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable UUID id, Principal principal) {
        templates.delete(currentUser.require(principal), id);
        return ResponseEntity.noContent().build();
    }

    /** Meta refused a call. Same shape as the WhatsApp settings page: the step, Meta's code and trace ID, and its message. */
    @ExceptionHandler(MetaCallException.class)
    public ResponseEntity<Map<String, Object>> metaRefused(MetaCallException e) {
        MetaError error = e.error();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", "meta_rejected");
        body.put("step", error.step());
        body.put("code", error.code());
        body.put("subcode", error.subcode());
        body.put("fbtraceId", error.fbtraceId());
        body.put("message", error.message());
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY).body(body);
    }
}
