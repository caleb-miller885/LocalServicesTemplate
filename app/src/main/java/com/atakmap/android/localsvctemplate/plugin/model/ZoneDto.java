package com.atakmap.android.localsvctemplate.plugin.model;

import com.atakmap.android.maps.MapItem;
import com.atakmap.android.maps.Shape;

import java.util.ArrayList;
import java.util.List;

/** A drawn zone: its shape on the map, what kind it is, and the nodes assigned to it. */
public class ZoneDto {

    /** The kinds of zone, each with the flag the zone tool puts on its shapes, and its look. */
    public enum Kind {
        AO("localsvctemplate.isAo", "AO", 0xFF43A047),
        EXCLUSION("localsvctemplate.isExclusion", "Exclusion zone", 0xFFE53935);

        public final String key;      // meta key on the shape: "true" for a zone of this kind
        public final String title;    // the shape's title: "AO 1", "Exclusion zone 2"...
        public final int colour;

        Kind(String key, String title, int colour) {
            this.key = key;
            this.title = title;
            this.colour = colour;
        }
    }

    public final Shape shape;
    public final Kind kind;
    public final List<NodeDto> nodes = new ArrayList<>();

    public ZoneDto(Shape shape, Kind kind) {
        this.shape = shape;
        this.kind = kind;
    }

    /** The kind from the flag the zone tool put on the shape, or null if it isn't a zone. */
    public static Kind kindOf(MapItem item) {
        if (item instanceof Shape)
            for (Kind k : Kind.values())
                if (item.hasMetaValue(k.key))
                    return k;
        return null;
    }

    public String uid() {
        return shape.getUID();
    }
}
