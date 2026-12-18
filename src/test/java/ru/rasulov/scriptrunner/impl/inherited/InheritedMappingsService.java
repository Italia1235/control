package ru.rasulov.scriptrunner.impl.inherited;

import ru.rasulov.scriptrunner.impl.BehaviourFixture.BehaviourMappings;

/** Public service type whose write methods are inherited from a non-public interface of another package. */
public interface InheritedMappingsService extends HiddenWrites {
    BehaviourMappings getMappings();
}
