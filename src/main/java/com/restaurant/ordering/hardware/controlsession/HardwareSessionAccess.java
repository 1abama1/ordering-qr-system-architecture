package com.restaurant.ordering.hardware.controlsession;

import java.security.Principal;
import java.util.UUID;

public interface HardwareSessionAccess {
    boolean owns(UUID control, String websocketSession, Principal principal);
}
