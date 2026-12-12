package com.creed.resource.security.api;

import com.creed.resource.security.service.NoteService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** {@code SCOPE_notes.admin} only (URL rule in {@code SecurityConfiguration}). */
@RestController
public class AdminController {

    private final NoteService notes;

    public AdminController(NoteService notes) {
        this.notes = notes;
    }

    /** How many notes each {@code sub} owns. */
    @GetMapping("/admin/notes/stats")
    public Map<String, Long> stats() {
        return notes.countByOwner();
    }
}
