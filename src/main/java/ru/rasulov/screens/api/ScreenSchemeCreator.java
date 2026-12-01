package ru.rasulov.screens.api;

import ru.rasulov.screens.api.dto.CreateScreenSchemeRequest;
import ru.rasulov.screens.api.dto.CreateScreenSchemeResponse;

/** Preview and single-use apply of the creation of ONE new Screen Scheme that is connected to nothing. */
public interface ScreenSchemeCreator {
    CreateScreenSchemeResponse create(CreateScreenSchemeRequest request);
}
