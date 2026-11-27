package com.pm.scaffold;

/** A tech stack PM can recognise in a project folder by its marker file. */
public enum Stack {
    MAVEN("pom.xml", "Maven"),
    NPM("package.json", "npm");

    public final String marker;
    public final String label;

    Stack(String marker, String label) {
        this.marker = marker;
        this.label = label;
    }
}
