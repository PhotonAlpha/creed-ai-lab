package com.creed.resource.security.service;

import com.creed.resource.security.api.dto.Note;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

/**
 * In-memory notes - the resource the scopes protect. URL rules decide by scope ({@code SecurityConfiguration}); what a
 * URL cannot know - who owns a note - is decided here, with {@code @PreAuthorize}.
 */
@Service("noteService")
public class NoteService {

    private final Map<Long, Note> notes = new ConcurrentHashMap<>();
    private final AtomicLong ids = new AtomicLong();
    private final Clock clock;

    public NoteService(Clock clock) {
        this.clock = clock;
    }

    public List<Note> list() {
        return notes.values().stream().sorted(Comparator.comparingLong(Note::id)).toList();
    }

    /** Notes per owner, owners sorted. */
    public Map<String, Long> countByOwner() {
        return notes.values().stream().collect(Collectors.groupingBy(Note::owner, java.util.TreeMap::new,
                Collectors.counting()));
    }

    public Note get(long id) {
        return find(id).orElseThrow(() -> notFound(id));
    }

    public Note create(String title, String content, String owner) {
        long id = ids.incrementAndGet();
        Note note = new Note(id, title, content, owner, clock.instant());
        notes.put(id, note);
        return note;
    }

    /**
     * The owner, or {@code SCOPE_notes.admin}. {@link #mayDelete} lets a missing note through, so that the caller
     * gets the 404 below rather than a 403 that would hide whether the id exists only for some callers.
     */
    @PreAuthorize("hasAuthority('SCOPE_notes.admin') or @noteService.mayDelete(#id, authentication)")
    public void delete(long id) {
        if (notes.remove(id) == null) {
            throw notFound(id);
        }
    }

    public boolean mayDelete(long id, Authentication authentication) {
        return find(id).map(n -> n.owner().equals(authentication.getName())).orElse(true);
    }

    private Optional<Note> find(long id) {
        return Optional.ofNullable(notes.get(id));
    }

    private static ResponseStatusException notFound(long id) {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "note " + id + " not found");
    }
}
