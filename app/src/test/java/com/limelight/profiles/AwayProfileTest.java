package com.limelight.profiles;

import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import org.junit.Test;

import java.util.Collections;
import java.util.List;
import java.util.UUID;

public class AwayProfileTest {
    private final SettingsProfile profile =
            new SettingsProfile(UUID.randomUUID(), "Away", 0, 0, Collections.<String, Object>emptyMap());
    private final List<SettingsProfile> profiles = Collections.singletonList(profile);

    @Test
    public void awayWithExistingProfileUsesIt() {
        assertSame(profile, ProfilesManager.pickAwayProfile(true, profile.getUuid().toString(), profiles));
    }

    @Test
    public void homeNoneOrDeletedProfileFallsBack() {
        assertNull(ProfilesManager.pickAwayProfile(false, profile.getUuid().toString(), profiles));
        assertNull(ProfilesManager.pickAwayProfile(true, "", profiles));
        assertNull(ProfilesManager.pickAwayProfile(true, UUID.randomUUID().toString(), profiles));
    }
}
