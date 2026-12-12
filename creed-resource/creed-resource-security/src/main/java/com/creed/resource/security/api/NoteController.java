package com.creed.resource.security.api;

import com.creed.resource.security.api.dto.Note;
import com.creed.resource.security.api.dto.NoteRequest;
import com.creed.resource.security.service.NoteService;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import java.util.List;

/**
 * Scope-protected resource: read = {@code SCOPE_notes.read}, create = {@code SCOPE_notes.write}, delete =
 * {@code SCOPE_notes.write} and (owner or {@code SCOPE_notes.admin}).
 */
@RestController
public class NoteController {

    private final NoteService notes;

    public NoteController(NoteService notes) {
        this.notes = notes;
    }

    @GetMapping("/notes")
    public List<Note> list() {
        return notes.list();
    }

    @GetMapping("/notes/{id}")
    public Note get(@PathVariable long id) {
        return notes.get(id);
    }

    @PostMapping("/notes")
    public ResponseEntity<Note> create(@Valid @RequestBody NoteRequest request, Authentication authentication) {
        Note note = notes.create(request.title(), request.content(), authentication.getName());
        return ResponseEntity.created(ServletUriComponentsBuilder.fromCurrentRequest().path("/{id}")
                .buildAndExpand(note.id()).toUri()).body(note);
    }

    @DeleteMapping("/notes/{id}")
    public ResponseEntity<Void> delete(@PathVariable long id) {
        notes.delete(id);
        return ResponseEntity.noContent().build();
    }
}
