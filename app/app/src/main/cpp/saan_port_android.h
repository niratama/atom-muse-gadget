/* sanoTTS-jp port header for Android (record 54).
 * The Arduino config defaults SAAN_PORT_HEADER to the ESP32
 * header (esp_attr.h / DRAM_ATTR); build-manual.sh overrides
 * it with this file. Placement attributes are a no-op here:
 * values are unchanged, only cache placement differs. */
#pragma once
#define SAAN_HOT_DATA
#define SAAN_HOT_CODE
