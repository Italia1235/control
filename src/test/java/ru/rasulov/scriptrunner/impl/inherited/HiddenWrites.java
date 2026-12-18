package ru.rasulov.scriptrunner.impl.inherited;

import ru.rasulov.scriptrunner.impl.BehaviourFixture.AddMappingRequest;

/** Non-public interface of another package: its methods cannot be invoked reflectively from the plugin code. */
interface HiddenWrites {
    void addMapping(AddMappingRequest request);

    void deleteProjectMapping(Long projectId, Long issueTypeId, String behaviourId);

    void deleteMappingsByBehaviourId(String behaviourId);

    void entered();
}
