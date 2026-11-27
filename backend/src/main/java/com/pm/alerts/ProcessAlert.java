package com.pm.alerts;

/** Something the user should hear about even when the UI is closed (shown as a tray notification). */
public record ProcessAlert(String title, String message, boolean error) {}
