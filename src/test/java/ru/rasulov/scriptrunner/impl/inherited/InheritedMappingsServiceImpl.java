package ru.rasulov.scriptrunner.impl.inherited;

import ru.rasulov.scriptrunner.impl.BehaviourFixture.AddMappingRequest;
import ru.rasulov.scriptrunner.impl.BehaviourFixture.BehaviourMappings;

import java.util.LinkedHashSet;

public final class InheritedMappingsServiceImpl implements InheritedMappingsService {
    @Override
    public BehaviourMappings getMappings() {
        return new BehaviourMappings(new LinkedHashSet<>(), new LinkedHashSet<>());
    }

    @Override
    public void addMapping(AddMappingRequest request) { }

    @Override
    public void deleteProjectMapping(Long projectId, Long issueTypeId, String behaviourId) { }

    @Override
    public void deleteMappingsByBehaviourId(String behaviourId) { }

    @Override
    public void entered() { }
}
