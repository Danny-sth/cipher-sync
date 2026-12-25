package com.vaultsync.model;

import jakarta.persistence.PostPersist;
import jakarta.persistence.PostRemove;
import jakarta.persistence.PostUpdate;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

/**
 * Tells of every file that came, changed or went, whoever did it: a device, an agent or the disk.
 * It hangs on the record rather than on the callers, so that no writer can forget to tell.
 */
@Component
@RequiredArgsConstructor
public class FileChanges {

    private final ApplicationEventPublisher events;

    /** @param path the stored, encrypted path. The file on the disk is already as it is to be */
    public record Changed(String path) {
    }

    @PostPersist
    @PostUpdate
    @PostRemove
    void tell(FileRecord file) {
        events.publishEvent(new Changed(file.getPath()));
    }
}
