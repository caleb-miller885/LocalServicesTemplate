// Implemented by the terrain service (":terrain"); ATAK's process binds to it and registers
// itself as the elevation provider. (Nothing can bind into ATAK's process, so ATAK calls first.)
package com.atakmap.android.localsvctemplate.plugin.terrain;

import com.atakmap.android.localsvctemplate.plugin.terrain.ITakElevationProvider;

interface ITerrainHost {
    /** Replaces any earlier provider. The terrain service notices if this one's process dies. */
    void registerProvider(ITakElevationProvider provider);
}
