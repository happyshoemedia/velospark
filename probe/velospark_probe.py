"""VeloSpark Probe: BLE diagnostic tool for VeloSparkP, VeloSparkS & VeloSpark.

Automatically discovers VeloSparkP (CPS Bridge, 0x1818), VeloSparkS (CSC Bridge, 0x1816),
and/or VeloSpark (Bike Console Service, 0x1818) without opening GATT connections during
discovery, yields briefly (~2s) when bridges and console are visible together so the bridges
claim console slots, validates BLE address type, GATT services/characteristics, and live
0x2A63 / 0x2A5B packets (5 packets by default, or an optional 1..300s monitor duration via
-d/--duration), then disconnects cleanly.
"""

from __future__ import annotations

import argparse
import asyncio
import struct
import sys
from collections.abc import Callable, Iterable, Sequence
from dataclasses import dataclass, field
from datetime import datetime
from typing import Any, Literal, NoReturn

from bleak import BleakClient, BleakScanner
from bleak.backends.characteristic import BleakGATTCharacteristic
from bleak.backends.device import BLEDevice
from bleak.backends.scanner import AdvertisementData
from bleak.exc import BleakError

# Standard 16-bit Bluetooth SIG UUIDs expanded to 128-bit Base UUID
CPS_SVC = "00001818-0000-1000-8000-00805F9B34FB"
CPS_MEAS = "00002A63-0000-1000-8000-00805F9B34FB"
CPS_FEAT = "00002A65-0000-1000-8000-00805F9B34FB"
SENSOR_LOC = "00002A5D-0000-1000-8000-00805F9B34FB"

CSC_SVC = "00001816-0000-1000-8000-00805F9B34FB"
CSC_MEAS = "00002A5B-0000-1000-8000-00805F9B34FB"
CSC_FEAT = "00002A5C-0000-1000-8000-00805F9B34FB"
SC_CTRL = "00002A55-0000-1000-8000-00805F9B34FB"

BATTERY_SVC = "0000180F-0000-1000-8000-00805F9B34FB"
BATTERY_LEVEL = "00002A19-0000-1000-8000-00805F9B34FB"
DEVICE_INFO_SVC = "0000180A-0000-1000-8000-00805F9B34FB"
MANUFACTURER_NAME = "00002A29-0000-1000-8000-00805F9B34FB"
MODEL_NUMBER = "00002A24-0000-1000-8000-00805F9B34FB"

# Precomputed lowercase UUIDs for zero-allocation comparisons in scan/GATT paths
_CPS_SVC_LOWER = CPS_SVC.lower()
_CPS_SVC_ALIASES = frozenset({_CPS_SVC_LOWER, "1818", "0x1818"})
_CSC_SVC_LOWER = CSC_SVC.lower()
_CSC_SVC_ALIASES = frozenset({_CSC_SVC_LOWER, "1816", "0x1816"})
_BATTERY_SVC_LOWER = BATTERY_SVC.lower()
_DEVICE_INFO_SVC_LOWER = DEVICE_INFO_SVC.lower()

# Precompiled binary codecs for Little-Endian GATT payloads
_STRUCT_CPS_HEADER = struct.Struct("<Hh")
_STRUCT_WHEEL_DATA = struct.Struct("<IH")
_STRUCT_CRANK_DATA = struct.Struct("<HH")
_STRUCT_UINT16_LE = struct.Struct("<H")
_STRUCT_UINT32_LE = struct.Struct("<I")

CPS_BRIDGE_NAME = "VeloSparkP"
CSC_BRIDGE_NAME = "VeloSparkS"
BRIDGE_NAME = CPS_BRIDGE_NAME
CONSOLE_NAME = "VeloSpark"

EXPECTED_SENSOR_LOC = 0x05  # Left Crank
EXPECTED_CPS_FEATURES = 0x0000000C  # Bit 2 (Wheel Rev) + Bit 3 (Crank Rev)
EXPECTED_CPS_FLAGS = 0x0030  # Bit 4 (Wheel Rev Present) + Bit 5 (Crank Rev Present)
EXPECTED_CSC_FEATURES = 0x0003  # Bit 0 (Wheel Rev) + Bit 1 (Crank Rev)
EXPECTED_CSC_FLAGS = 0x03  # Bit 0 (Wheel Rev Present) + Bit 1 (Crank Rev Present)

WHEEL_CIRC_M = 2.096  # Standard 700x23C / 2096 mm wheel size
MPH_TO_MPS = 0.44704
MPS_TO_MPH = 1.0 / MPH_TO_MPS
METERS_PER_MILE = 1609.344
INV_METERS_PER_MILE = 1.0 / METERS_PER_MILE
WHEEL_TICKS_PER_SEC = 2048.0
CSC_WHEEL_TICKS_PER_SEC = 1024.0
CRANK_RPM_FACTOR = 60.0 * 1024.0

# Half-space modular thresholds (RFC 1982) distinguishing counter wrap-around from reset
_UINT32_HALF = 0x80000000
_UINT16_HALF = 0x8000

REQUIRED_PACKETS = 5
MIN_DURATION_SECONDS = 1
MAX_DURATION_SECONDS = 300
BRIDGE_YIELD_SECONDS = 2.0
POST_SCAN_SETTLE_SECONDS = 0.75
CONSOLE_GRACE_SECONDS = 2.5
WINRT_ADV_COMPLETION_SECONDS = 0.5
SCAN_TIMEOUT_SECONDS = 8.0
RETRY_SCAN_TIMEOUT_SECONDS = 5.0
RETRY_BACKOFF_SECONDS = 2.0
CONNECT_TIMEOUT_SECONDS = 15.0
GATT_READ_TIMEOUT_SECONDS = 5.0
DISCONNECT_TIMEOUT_SECONDS = 30.0
STOP_NOTIFY_TIMEOUT_SECONDS = 2.0
PACKET_TIMEOUT_SECONDS = 8.0
STREAM_DEADLINE_SECONDS = 15.0
NOTIFY_QUEUE_MAXSIZE = 64

SENSOR_LOCATIONS: dict[int, str] = {
    0: "Other",
    1: "Top of shoe",
    2: "In shoe",
    3: "Hip",
    4: "Front Wheel",
    5: "Left Crank",
    6: "Right Crank",
    7: "Left Pedal",
    8: "Right Pedal",
    9: "Front Hub",
    10: "Rear Dropout",
    11: "Chainstay",
    12: "Rear Wheel",
    13: "Rear Hub",
    14: "Chest",
    15: "Spider",
    16: "Chain Ring",
}

CPS_FEATURE_BITS: dict[int, str] = {
    0: "Pedal Power Balance",
    1: "Accumulated Torque",
    2: "Wheel Revolution Data",
    3: "Crank Revolution Data",
    4: "Extreme Magnitudes",
    5: "Extreme Angles",
    6: "Top/Bottom Dead Spot Angles",
    7: "Accumulated Energy",
    8: "Offset Compensation Indicator",
    9: "Offset Compensation",
    10: "Content Masking",
    11: "Multiple Sensor Locations",
    12: "Crank Length Adjustment",
    13: "Chain Length Adjustment",
    14: "Chain Weight Adjustment",
    15: "Span Length Adjustment",
    16: "Sensor Measurement Context",
    17: "Instantaneous Measurement Direction",
    18: "Factory Calibration Date",
    19: "Enhanced Offset Compensation",
}


@dataclass(frozen=True, slots=True)
class CPSMeasurement:
    """Decoded 0x2A63 (CPS) or 0x2A5B (CSC) measurement payload."""

    flags: int
    watts: int
    wheel_revs: int | None = None
    wheel_time_ticks: int | None = None
    crank_revs: int | None = None
    crank_time_1024: int | None = None


@dataclass(frozen=True, slots=True)
class CPSMetrics:
    """Computed live speed, distance, and cadence metrics from cumulative 0x2A63 counters."""

    speed_mph: float
    speed_kmh: float
    distance_km: float
    distance_mi: float
    cadence_rpm: float

    def __getitem__(self, key: str) -> float:
        try:
            val = getattr(self, key)
        except AttributeError as exc:
            raise KeyError(key) from exc
        if isinstance(val, float):
            return val
        raise KeyError(key)


@dataclass(slots=True)
class ScanResult:
    """Discovered VeloSpark targets from BLE advertisement scanning."""

    cps_bridge: BLEDevice | None = None
    csc_bridge: BLEDevice | None = None
    console: BLEDevice | None = None
    console_candidates: list[BLEDevice] = field(default_factory=list)

    @property
    def bridge(self) -> BLEDevice | None:
        return self.cps_bridge


def decode_cps_measurement(data: bytes | bytearray | memoryview) -> CPSMeasurement:
    """Decode and bounds-check a Little-Endian 0x2A63 Cycling Power Measurement packet."""
    total_len = len(data)
    if total_len < 4:
        raise ValueError(f"Packet too short: {total_len} bytes (expected >= 4)")

    flags, watts = _STRUCT_CPS_HEADER.unpack_from(data, 0)
    offset = 4

    if flags & 0x0001:  # Pedal Power Balance Present (uint8)
        offset += 1
        if total_len < offset:
            raise ValueError(f"Truncated Pedal Power Balance ({total_len} bytes)")

    if flags & 0x0004:  # Accumulated Torque Present (uint16)
        offset += 2
        if total_len < offset:
            raise ValueError(f"Truncated Accumulated Torque ({total_len} bytes)")

    wheel_revs: int | None = None
    wheel_time_2048: int | None = None
    if flags & 0x0010:  # Wheel Revolution Data Present (uint32 + uint16)
        if total_len < offset + 6:
            raise ValueError(f"Truncated Wheel Revolution Data ({total_len} bytes)")
        wheel_revs, wheel_time_2048 = _STRUCT_WHEEL_DATA.unpack_from(data, offset)
        offset += 6

    crank_revs: int | None = None
    crank_time_1024: int | None = None
    if flags & 0x0020:  # Crank Revolution Data Present (uint16 + uint16)
        if total_len < offset + 4:
            raise ValueError(f"Truncated Crank Revolution Data ({total_len} bytes)")
        crank_revs, crank_time_1024 = _STRUCT_CRANK_DATA.unpack_from(data, offset)
        offset += 4

    # Validate remaining Bluetooth SIG 0x2A63 optional fields so truncated packets never pass
    trailing_bytes = (
        (4 if flags & 0x0040 else 0)  # Extreme Force Magnitudes (2x sint16)
        + (4 if flags & 0x0080 else 0)  # Extreme Torque Magnitudes (2x sint16)
        + (3 if flags & 0x0100 else 0)  # Extreme Angles (uint24)
        + (2 if flags & 0x0200 else 0)  # Top Dead Spot Angle (uint16)
        + (2 if flags & 0x0400 else 0)  # Bottom Dead Spot Angle (uint16)
        + (2 if flags & 0x0800 else 0)  # Accumulated Energy (uint16)
    )
    if total_len < offset + trailing_bytes:
        raise ValueError(
            f"Truncated optional 0x2A63 fields: {total_len} bytes "
            f"(expected >= {offset + trailing_bytes} for Flags=0x{flags:04X})"
        )

    return CPSMeasurement(
        flags=flags,
        watts=watts,
        wheel_revs=wheel_revs,
        wheel_time_ticks=wheel_time_2048,
        crank_revs=crank_revs,
        crank_time_1024=crank_time_1024,
    )


def decode_csc_measurement(data: bytes | bytearray | memoryview) -> CPSMeasurement:
    """Decode and bounds-check a Little-Endian 0x2A5B CSC Measurement packet."""
    total_len = len(data)
    if total_len < 1:
        raise ValueError(f"Packet too short: {total_len} bytes (expected >= 1)")

    flags = data[0]
    offset = 1

    wheel_revs: int | None = None
    wheel_time_1024: int | None = None
    if flags & 0x01:  # Wheel Revolution Data Present (uint32 + uint16, 1/1024 s)
        if total_len < offset + 6:
            raise ValueError(f"Truncated CSC Wheel Revolution Data ({total_len} bytes)")
        wheel_revs, wheel_time_1024 = _STRUCT_WHEEL_DATA.unpack_from(data, offset)
        offset += 6

    crank_revs: int | None = None
    crank_time_1024: int | None = None
    if flags & 0x02:  # Crank Revolution Data Present (uint16 + uint16, 1/1024 s)
        if total_len < offset + 4:
            raise ValueError(f"Truncated CSC Crank Revolution Data ({total_len} bytes)")
        crank_revs, crank_time_1024 = _STRUCT_CRANK_DATA.unpack_from(data, offset)
        offset += 4

    return CPSMeasurement(
        flags=flags,
        watts=0,
        wheel_revs=wheel_revs,
        wheel_time_ticks=wheel_time_1024,
        crank_revs=crank_revs,
        crank_time_1024=crank_time_1024,
    )


class CPSMonitorState:
    """Tracks cumulative wheel/crank revolutions to compute speed, distance, and cadence."""

    __slots__ = (
        "prev_crank_revs",
        "prev_crank_time_1024",
        "prev_wheel_revs",
        "prev_wheel_time_ticks",
        "start_wheel_revs",
        "wheel_circ_m",
        "wheel_ticks_per_sec",
    )

    def __init__(
        self,
        wheel_circ_m: float = WHEEL_CIRC_M,
        wheel_ticks_per_sec: float = WHEEL_TICKS_PER_SEC,
    ) -> None:
        self.wheel_circ_m = wheel_circ_m
        self.wheel_ticks_per_sec = wheel_ticks_per_sec
        self.start_wheel_revs: int | None = None
        self.prev_wheel_revs: int | None = None
        self.prev_wheel_time_ticks: int | None = None
        self.prev_crank_revs: int | None = None
        self.prev_crank_time_1024: int | None = None

    def update(self, meas: CPSMeasurement) -> CPSMetrics:
        """Update state with a new CPSMeasurement and return computed live metrics."""
        speed_mps = 0.0
        distance_m = 0.0
        cadence_rpm = 0.0

        if meas.wheel_revs is not None and meas.wheel_time_ticks is not None:
            if self.start_wheel_revs is None:
                self.start_wheel_revs = meas.wheel_revs

            if self.prev_wheel_revs is not None and self.prev_wheel_time_ticks is not None:
                d_revs = (meas.wheel_revs - self.prev_wheel_revs) & 0xFFFFFFFF
                d_ticks = (meas.wheel_time_ticks - self.prev_wheel_time_ticks) & 0xFFFF
                if d_revs >= _UINT32_HALF:
                    # Upstream service restarted and reset cumulative wheel revolutions
                    self.start_wheel_revs = meas.wheel_revs
                elif d_revs > 0 and d_ticks > 0:
                    speed_mps = (d_revs * self.wheel_circ_m * self.wheel_ticks_per_sec) / d_ticks

            total_revs = (meas.wheel_revs - self.start_wheel_revs) & 0xFFFFFFFF
            if total_revs >= _UINT32_HALF:
                self.start_wheel_revs = meas.wheel_revs
                total_revs = 0
            distance_m = total_revs * self.wheel_circ_m

            self.prev_wheel_revs = meas.wheel_revs
            self.prev_wheel_time_ticks = meas.wheel_time_ticks

        if meas.crank_revs is not None and meas.crank_time_1024 is not None:
            if self.prev_crank_revs is not None and self.prev_crank_time_1024 is not None:
                d_crank = (meas.crank_revs - self.prev_crank_revs) & 0xFFFF
                d_ticks = (meas.crank_time_1024 - self.prev_crank_time_1024) & 0xFFFF
                if 0 < d_crank < _UINT16_HALF and d_ticks > 0:
                    cadence_rpm = (d_crank * CRANK_RPM_FACTOR) / d_ticks

            self.prev_crank_revs = meas.crank_revs
            self.prev_crank_time_1024 = meas.crank_time_1024

        return CPSMetrics(
            speed_mph=speed_mps * MPS_TO_MPH,
            speed_kmh=speed_mps * 3.6,
            distance_km=distance_m * 0.001,
            distance_mi=distance_m * INV_METERS_PER_MILE,
            cadence_rpm=cadence_rpm,
        )


def _classify_random_mac(address: str) -> str:
    """Classify a random BLE MAC address using its two most significant bits (Core Spec 6.B.1.3)."""
    normalized = address.replace("-", ":") if "-" in address else address
    parts = normalized.split(":")
    if len(parts) == 6 and all(len(p) == 2 for p in parts):
        try:
            msb = int(parts[0], 16) >> 6
            if msb == 0b01:
                return "Rotating RPA"
            if msb == 0b11:
                return "Static Random"
            if msb == 0b00:
                return "Non-Resolvable Private (NRPA)"
            return "Random (Reserved)"
        except ValueError:
            pass
    return "Random"


def inspect_address_type(device: BLEDevice) -> tuple[str, str]:
    """Return (normalized_type, human_label) for a BLEDevice if exposed by the OS backend.

    normalized_type is one of: 'public', 'rpa', 'random', 'unknown'.
    """
    raw_type: str | None = None
    details = device.details

    if isinstance(details, dict):
        props = details.get("props")
        if isinstance(props, dict):
            addr_type = props.get("AddressType")
            if isinstance(addr_type, str):
                raw_type = addr_type.lower()
    elif details is not None:
        # On Windows (WinRT), device.details is _RawAdvData(adv=..., scan=...)
        adv_args = getattr(details, "adv", None) or getattr(details, "scan", None) or details
        win_type = getattr(adv_args, "bluetooth_address_type", None)
        if win_type is not None:
            name_str = str(getattr(win_type, "name", win_type)).lower()
            if "public" in name_str or win_type == 0 or name_str == "0":
                raw_type = "public"
            elif "random" in name_str or win_type == 1 or name_str == "1":
                raw_type = "random"

    if raw_type == "public":
        return "public", "Public MAC"
    if raw_type == "random":
        label = _classify_random_mac(device.address)
        return ("rpa" if label == "Rotating RPA" else "random"), label
    return "unknown", "Unavailable from OS backend"


def _has_cps_uuid(service_uuids: Iterable[str] | None) -> bool:
    """Return True if 0x1818 Cycling Power Service is present in advertised service UUIDs."""
    if not service_uuids:
        return False
    for uuid_str in service_uuids:
        if uuid_str.lower() in _CPS_SVC_ALIASES:
            return True
    return False


def _has_csc_uuid(service_uuids: Iterable[str] | None) -> bool:
    """Return True if 0x1816 Cycling Speed & Cadence Service is present in advertised UUIDs."""
    if not service_uuids:
        return False
    for uuid_str in service_uuids:
        if uuid_str.lower() in _CSC_SVC_ALIASES:
            return True
    return False


def _has_complete_winrt_details(device: BLEDevice) -> bool:
    """Return False only when WinRT created _RawAdvData with SCAN_RSP before ADV_IND arrived.

    Bleak's WinRT client reads `device.details.adv.bluetooth_address` when passed a BLEDevice,
    which raises AttributeError if `details.adv` is still None.
    """
    details = device.details
    if details is not None and hasattr(details, "adv") and hasattr(details, "scan"):
        return getattr(details, "adv", None) is not None
    return True


async def _wait_until(event: asyncio.Event, deadline: float) -> bool:
    """Await `event` until `deadline` (monotonic loop time), returning True if set in time."""
    remaining = deadline - asyncio.get_running_loop().time()
    if remaining <= 0:
        return event.is_set()
    try:
        await asyncio.wait_for(event.wait(), timeout=remaining)
        return True
    except asyncio.TimeoutError:
        return event.is_set()


async def discover_targets(scan_timeout: float, target_mode: str = "auto") -> ScanResult:
    """Scan BLE advertisements for VeloSparkP (CPS), VeloSparkS (CSC), and VeloSpark (Console)."""
    result = ScanResult()
    any_detected = asyncio.Event()
    cps_detected = asyncio.Event()
    csc_detected = asyncio.Event()
    console_detected = asyncio.Event()
    both_bridges_detected = asyncio.Event()
    cps_ready = asyncio.Event()
    csc_ready = asyncio.Event()
    console_ready = asyncio.Event()

    def on_detect(device: BLEDevice, adv: AdvertisementData) -> None:
        # Fast-reject ambient BLE traffic before touching UUID strings
        name = adv.local_name or device.name
        if name not in (CPS_BRIDGE_NAME, CSC_BRIDGE_NAME, CONSOLE_NAME):
            return

        if name == CPS_BRIDGE_NAME:
            if not _has_cps_uuid(adv.service_uuids):
                return
            result.cps_bridge = device
            any_detected.set()
            cps_detected.set()
            if csc_detected.is_set():
                both_bridges_detected.set()
            if _has_complete_winrt_details(device):
                cps_ready.set()
        elif name == CSC_BRIDGE_NAME:
            if not _has_csc_uuid(adv.service_uuids):
                return
            result.csc_bridge = device
            any_detected.set()
            csc_detected.set()
            if cps_detected.is_set():
                both_bridges_detected.set()
            if _has_complete_winrt_details(device):
                csc_ready.set()
        else:
            if not _has_cps_uuid(adv.service_uuids):
                return
            result.console = device
            candidates = result.console_candidates
            for idx, existing in enumerate(candidates):
                if existing.address == device.address:
                    del candidates[idx]
                    break
            candidates.append(device)
            any_detected.set()
            console_detected.set()
            if _has_complete_winrt_details(device):
                console_ready.set()

    loop = asyncio.get_running_loop()
    deadline = loop.time() + scan_timeout

    async with BleakScanner(detection_callback=on_detect):
        if target_mode == "cps":
            if await _wait_until(cps_detected, deadline) and not cps_ready.is_set():
                adv_deadline = min(deadline, loop.time() + WINRT_ADV_COMPLETION_SECONDS)
                await _wait_until(cps_ready, adv_deadline)
        elif target_mode == "csc":
            if await _wait_until(csc_detected, deadline) and not csc_ready.is_set():
                adv_deadline = min(deadline, loop.time() + WINRT_ADV_COMPLETION_SECONDS)
                await _wait_until(csc_ready, adv_deadline)
        elif target_mode == "console":
            if await _wait_until(console_detected, deadline) and not console_ready.is_set():
                adv_deadline = min(deadline, loop.time() + WINRT_ADV_COMPLETION_SECONDS)
                await _wait_until(console_ready, adv_deadline)
        elif await _wait_until(any_detected, deadline):
            # In auto mode, wait briefly so both VeloSparkP and VeloSparkS are discovered
            grace_deadline = min(deadline, loop.time() + CONSOLE_GRACE_SECONDS)
            if not both_bridges_detected.is_set():
                await _wait_until(both_bridges_detected, grace_deadline)

            adv_deadline = min(deadline, loop.time() + WINRT_ADV_COMPLETION_SECONDS)
            if cps_detected.is_set() and not cps_ready.is_set():
                await _wait_until(cps_ready, adv_deadline)
            if csc_detected.is_set() and not csc_ready.is_set():
                await _wait_until(csc_ready, adv_deadline)
            if (
                console_detected.is_set()
                and not both_bridges_detected.is_set()
                and not console_ready.is_set()
            ):
                await _wait_until(console_ready, adv_deadline)

    has_bridge = result.cps_bridge is not None or result.csc_bridge is not None
    if has_bridge and result.console is not None and target_mode == "auto":
        print(
            f"[INFO] Bridge and {CONSOLE_NAME} detected; "
            f"yielding {BRIDGE_YIELD_SECONDS:.1f}s for Bridge to claim Console slot..."
        )
        await asyncio.sleep(BRIDGE_YIELD_SECONDS)
    elif has_bridge or result.console is not None:
        # Let OS BLE stack finish scanner teardown before opening a GATT connection
        await asyncio.sleep(POST_SCAN_SETTLE_SECONDS)

    return result


def print_missing_checklist() -> None:
    """Print actionable troubleshooting steps when no VeloSpark device is found."""
    print(
        f"[FAIL] Neither {CPS_BRIDGE_NAME} (0x1818), {CSC_BRIDGE_NAME} (0x1816), "
        f"nor {CONSOLE_NAME} (0x1818) found."
    )
    print()
    print("Startup Checklist:")
    print("  1. Bike Console: Awake with Bluetooth ON and VeloSparkService running?")
    print("  2. Bridge:       VeloSpark Bridge plugged into USB power?")
    print("  3. Host Radio:   Running on Windows 11, macOS, or Linux with Bluetooth ON?")


def _check_address(device: BLEDevice, is_bridge: bool) -> bool:
    """Validate and print BLE address type for Bridge (Public MAC) or Console (Rotating RPA)."""
    addr_kind, addr_label = inspect_address_type(device)
    if is_bridge:
        if addr_kind == "public":
            print(f"[PASS] Address Type:   {device.address} ({addr_label})")
            return True
        if addr_kind == "unknown":
            print(f"[WARN] Address Type:   {device.address} ({addr_label}; expected Public MAC)")
            return True
        print(f"[FAIL] Address Type:   {device.address} ({addr_label}; expected Public MAC)")
        return False

    if addr_kind == "rpa":
        print(f"[PASS] Address Type:   {device.address} ({addr_label})")
        return True
    if addr_kind in ("random", "unknown"):
        print(f"[WARN] Address Type:   {device.address} ({addr_label}; expected Rotating RPA)")
        return True
    print(f"[FAIL] Address Type:   {device.address} ({addr_label}; expected Rotating RPA)")
    return False


def _find_service_characteristics(
    client: BleakClient,
    service_uuid_lower: str,
    char_uuid: str,
    required_prop: str | None = None,
    strict_prop: bool = False,
) -> list[BleakGATTCharacteristic]:
    """Return matching characteristics inside a target GATT service to avoid UUID ambiguity."""
    target_char = char_uuid.lower()
    matches: list[BleakGATTCharacteristic] = []
    for svc in client.services:
        if svc.uuid.lower() != service_uuid_lower:
            continue
        for char in svc.characteristics:
            if char.uuid.lower() == target_char:
                matches.append(char)

    if required_prop is not None:
        filtered = [c for c in matches if required_prop in c.properties]
        if filtered or strict_prop:
            return filtered
    return matches


def _find_cps_characteristics(
    client: BleakClient,
    char_uuid: str,
    required_prop: str | None = None,
    strict_prop: bool = False,
) -> list[BleakGATTCharacteristic]:
    """Return matching characteristics inside 0x1818 service(s) to avoid UUID ambiguity."""
    return _find_service_characteristics(
        client,
        _CPS_SVC_LOWER,
        char_uuid,
        required_prop=required_prop,
        strict_prop=strict_prop,
    )


async def _read_service_char(
    client: BleakClient,
    service_uuid_lower: str,
    service_label: str,
    char_uuid: str,
) -> bytearray:
    """Read a characteristic within a specific service with a bounded per-read timeout."""
    chars = _find_service_characteristics(
        client,
        service_uuid_lower,
        char_uuid,
        required_prop="read",
    )
    if not chars:
        raise ValueError(f"Characteristic {char_uuid} not found in {service_label}")

    last_exc: Exception | None = None
    for char in chars:
        try:
            return await asyncio.wait_for(
                client.read_gatt_char(char),
                timeout=GATT_READ_TIMEOUT_SECONDS,
            )
        except Exception as exc:
            last_exc = exc
    if last_exc is not None:
        raise last_exc
    raise ValueError(f"Characteristic {char_uuid} not found in {service_label}")


async def _read_cps_char(client: BleakClient, char_uuid: str) -> bytearray:
    """Read a 0x1818 characteristic by object/handle with a bounded per-read timeout."""
    return await _read_service_char(client, _CPS_SVC_LOWER, "0x1818", char_uuid)


async def _validate_bridge_companion_services(client: BleakClient, service_uuids: set[str]) -> bool:
    """Validate companion 0x180F and 0x180A services and required characteristics on Bridge."""
    ok = True
    has_battery = _BATTERY_SVC_LOWER in service_uuids
    if has_battery:
        print("[PASS] Service 0x180F Battery Service present")
        try:
            batt_raw = await _read_service_char(client, _BATTERY_SVC_LOWER, "0x180F", BATTERY_LEVEL)
            if len(batt_raw) < 1 or batt_raw[0] > 100:
                val_desc = "0 bytes" if len(batt_raw) < 1 else f"{batt_raw[0]}% (expected 0..100%)"
                print(f"[FAIL] Char 0x2A19:    Invalid Battery Level ({val_desc})")
                ok = False
            else:
                print(f"[PASS] Char 0x2A19:    {batt_raw[0]}% (Battery Level)")
        except Exception as exc:
            print(f"[FAIL] Char 0x2A19:    Read failed ({exc})")
            ok = False
    else:
        print("[FAIL] Service 0x180F Battery Service missing (required for watch compatibility)")
        ok = False

    has_device_info = _DEVICE_INFO_SVC_LOWER in service_uuids
    if has_device_info:
        print("[PASS] Service 0x180A Device Information present")
        for char_uuid, short_id, label in (
            (MANUFACTURER_NAME, "0x2A29", "Manufacturer"),
            (MODEL_NUMBER, "0x2A24", "Model"),
        ):
            try:
                raw = await _read_service_char(client, _DEVICE_INFO_SVC_LOWER, "0x180A", char_uuid)
                text = raw.decode("utf-8", errors="replace").rstrip("\x00").strip()
                if not text:
                    print(f"[FAIL] Char {short_id}:    Empty {label} string")
                    ok = False
                else:
                    print(f"[PASS] Char {short_id}:    {text} ({label})")
            except Exception as exc:
                print(f"[FAIL] Char {short_id}:    Read failed ({exc})")
                ok = False
    else:
        print("[FAIL] Service 0x180A Device Information missing (required for watch compatibility)")
        ok = False

    return ok


def _describe_cps_features(feat_val: int) -> str:
    """Format all set bits in a 32-bit 0x2A65 Cycling Power Feature mask."""
    if feat_val == 0:
        return "None"
    active: list[str] = []
    for bit in range(32):
        if feat_val & (1 << bit):
            active.append(CPS_FEATURE_BITS.get(bit, f"Bit {bit}"))
    return ", ".join(active)


async def _validate_sc_control_point(client: BleakClient) -> bool:
    """Verify 0x2A55 SC Control Point accepts writes and indicates 0x10 <op> 0x02."""
    sc_chars = _find_service_characteristics(client, _CSC_SVC_LOWER, SC_CTRL)
    if not sc_chars:
        print("[FAIL] Char 0x2A55:    SC Control Point missing in 0x1816")
        return False

    sc_char = sc_chars[0]
    resp_event = asyncio.Event()
    resp_bytes: bytes | None = None

    def on_indicate(_char: BleakGATTCharacteristic, data: bytearray) -> None:
        nonlocal resp_bytes
        resp_bytes = bytes(data)
        resp_event.set()

    try:
        await asyncio.wait_for(
            client.start_notify(sc_char, on_indicate),
            timeout=GATT_READ_TIMEOUT_SECONDS,
        )
        try:
            await asyncio.wait_for(
                client.write_gatt_char(sc_char, b"\x01\x00\x00\x00\x00", response=True),
                timeout=GATT_READ_TIMEOUT_SECONDS,
            )
            await asyncio.wait_for(resp_event.wait(), timeout=GATT_READ_TIMEOUT_SECONDS)
        finally:
            try:
                await asyncio.wait_for(
                    client.stop_notify(sc_char),
                    timeout=STOP_NOTIFY_TIMEOUT_SECONDS,
                )
            except Exception:
                pass
    except Exception as exc:
        print(f"[FAIL] Char 0x2A55:    SC Control Point check failed ({exc})")
        return False

    if resp_bytes == b"\x10\x01\x02":
        print("[PASS] Char 0x2A55:    SC Control Point (0x10 0x01 0x02 Op Code Not Supported)")
        return True
    print(f"[FAIL] Char 0x2A55:    Unexpected SC Control Point response {resp_bytes!r}")
    return False


async def _validate_csc_gatt(client: BleakClient, service_uuids: set[str]) -> bool:
    """Validate required GATT services and Cycling Speed & Cadence characteristics."""
    all_ok = True
    if _CSC_SVC_LOWER in service_uuids:
        print("[PASS] Service 0x1816: Cycling Speed & Cadence Service present")
    else:
        print("[FAIL] Service 0x1816: Cycling Speed & Cadence Service missing")
        return False

    if _CPS_SVC_LOWER in service_uuids:
        print("[FAIL] Service 0x1818: Cycling Power Service must NOT be present on VeloSparkS")
        all_ok = False

    if not await _validate_bridge_companion_services(client, service_uuids):
        all_ok = False

    meas_all = _find_service_characteristics(client, _CSC_SVC_LOWER, CSC_MEAS)
    meas_notify = _find_service_characteristics(
        client,
        _CSC_SVC_LOWER,
        CSC_MEAS,
        required_prop="notify",
        strict_prop=True,
    )
    if meas_notify:
        print("[PASS] Char 0x2A5B:    CSC Measurement (notify)")
    elif meas_all:
        print("[FAIL] Char 0x2A5B:    Notify property missing on CSC Measurement")
        all_ok = False
    else:
        print("[FAIL] Char 0x2A5B:    CSC Measurement missing in 0x1816")
        all_ok = False

    try:
        feat_raw = await _read_service_char(client, _CSC_SVC_LOWER, "0x1816", CSC_FEAT)
        if len(feat_raw) < 2:
            print(f"[FAIL] Char 0x2A5C:    Invalid length ({len(feat_raw)} bytes)")
            all_ok = False
        else:
            feat_val = _STRUCT_UINT16_LE.unpack_from(feat_raw, 0)[0]
            if feat_val == EXPECTED_CSC_FEATURES:
                print(
                    f"[PASS] Char 0x2A5C:    0x{feat_val:04X} "
                    "(Wheel Revolution Data, Crank Revolution Data)"
                )
            else:
                print(
                    f"[FAIL] Char 0x2A5C:    0x{feat_val:04X} "
                    f"(expected 0x{EXPECTED_CSC_FEATURES:04X})"
                )
                all_ok = False
    except Exception as exc:
        print(f"[FAIL] Char 0x2A5C:    Read failed ({exc})")
        all_ok = False

    try:
        loc_raw = await _read_service_char(client, _CSC_SVC_LOWER, "0x1816", SENSOR_LOC)
        if len(loc_raw) < 1:
            print("[FAIL] Char 0x2A5D:    Invalid length (0 bytes)")
            all_ok = False
        else:
            loc_val = loc_raw[0]
            loc_name = SENSOR_LOCATIONS.get(loc_val, f"Unknown (0x{loc_val:02X})")
            if loc_val == EXPECTED_SENSOR_LOC:
                print(f"[PASS] Char 0x2A5D:    0x{loc_val:02X} ({loc_name})")
            else:
                print(
                    f"[FAIL] Char 0x2A5D:    0x{loc_val:02X} ({loc_name}; expected 0x05 Left Crank)"
                )
                all_ok = False
    except Exception as exc:
        print(f"[FAIL] Char 0x2A5D:    Read failed ({exc})")
        all_ok = False

    if not await _validate_sc_control_point(client):
        all_ok = False

    return all_ok


async def _validate_gatt(
    client: BleakClient,
    is_bridge: bool,
    profile: Literal["cps", "csc"] = "cps",
) -> bool:
    """Validate required GATT services and Cycling Power or CSC characteristics."""
    service_uuids = {svc.uuid.lower() for svc in client.services}
    if profile == "csc":
        return await _validate_csc_gatt(client, service_uuids)

    all_ok = True
    cps_services = [svc for svc in client.services if svc.uuid.lower() == _CPS_SVC_LOWER]

    if cps_services:
        print("[PASS] Service 0x1818: Cycling Power Service present")
    else:
        print("[FAIL] Service 0x1818: Cycling Power Service missing")
        return False

    if is_bridge and _CSC_SVC_LOWER in service_uuids:
        print("[FAIL] Service 0x1816: CSC Service must NOT be present on VeloSparkP")
        all_ok = False

    if is_bridge and not await _validate_bridge_companion_services(client, service_uuids):
        all_ok = False

    # 0x2A63 Cycling Power Measurement (Notify)
    meas_all = _find_cps_characteristics(client, CPS_MEAS)
    meas_notify = _find_cps_characteristics(
        client,
        CPS_MEAS,
        required_prop="notify",
        strict_prop=True,
    )
    if meas_notify:
        print("[PASS] Char 0x2A63:    Cycling Power Measurement (notify)")
    elif meas_all:
        print("[FAIL] Char 0x2A63:    Notify property missing on Cycling Power Measurement")
        all_ok = False
    else:
        print("[FAIL] Char 0x2A63:    Cycling Power Measurement missing in 0x1818")
        all_ok = False

    # 0x2A5D Sensor Location
    try:
        loc_raw = await _read_cps_char(client, SENSOR_LOC)
        if len(loc_raw) < 1:
            print("[FAIL] Char 0x2A5D:    Invalid length (0 bytes)")
            all_ok = False
        else:
            loc_val = loc_raw[0]
            loc_name = SENSOR_LOCATIONS.get(loc_val, f"Unknown (0x{loc_val:02X})")
            if loc_val == EXPECTED_SENSOR_LOC:
                print(f"[PASS] Char 0x2A5D:    0x{loc_val:02X} ({loc_name})")
            elif is_bridge:
                print(
                    f"[FAIL] Char 0x2A5D:    0x{loc_val:02X} "
                    f"({loc_name}; Garmin profile requires 0x05 Left Crank)"
                )
                all_ok = False
            else:
                print(
                    f"[WARN] Char 0x2A5D:    0x{loc_val:02X} ({loc_name}; expected 0x05 Left Crank)"
                )
    except Exception as exc:
        print(f"[FAIL] Char 0x2A5D:    Read failed ({exc})")
        all_ok = False

    # 0x2A65 Cycling Power Feature
    try:
        feat_raw = await _read_cps_char(client, CPS_FEAT)
        if len(feat_raw) < 4:
            print(f"[FAIL] Char 0x2A65:    Invalid length ({len(feat_raw)} bytes)")
            all_ok = False
        else:
            feat_val = _STRUCT_UINT32_LE.unpack_from(feat_raw, 0)[0]
            feat_desc = _describe_cps_features(feat_val)
            if feat_val == EXPECTED_CPS_FEATURES:
                print(f"[PASS] Char 0x2A65:    0x{feat_val:08X} ({feat_desc})")
            elif not is_bridge and (feat_val & EXPECTED_CPS_FEATURES) == EXPECTED_CPS_FEATURES:
                print(f"[WARN] Char 0x2A65:    0x{feat_val:08X} ({feat_desc}; expected 0x0000000C)")
            else:
                reason = (
                    "Garmin profile requires 0x0000000C"
                    if is_bridge
                    else "missing Wheel/Crank Rev bits 0x0000000C"
                )
                print(f"[FAIL] Char 0x2A65:    0x{feat_val:08X} ({feat_desc}; {reason})")
                all_ok = False
    except Exception as exc:
        print(f"[FAIL] Char 0x2A65:    Read failed ({exc})")
        all_ok = False

    return all_ok


async def _verify_live_packets(
    client: BleakClient,
    disconnected_event: asyncio.Event | None = None,
    duration: int | None = None,
    profile: Literal["cps", "csc"] = "cps",
) -> tuple[int, bool, bool]:
    """Subscribe to 0x2A63 or 0x2A5B and collect REQUIRED_PACKETS or monitor for `duration`s.

    Enforces both a per-packet idle timeout and an overall stream deadline so malformed
    packet floods or mid-stream disconnects can never hold a BLE slot indefinitely.
    Returns (valid_packet_count, flags_ok).
    """
    is_csc = profile == "csc"
    svc_uuid = _CSC_SVC_LOWER if is_csc else _CPS_SVC_LOWER
    meas_uuid = CSC_MEAS if is_csc else CPS_MEAS
    meas_label = "0x2A5B" if is_csc else "0x2A63"
    expected_flags = EXPECTED_CSC_FLAGS if is_csc else EXPECTED_CPS_FLAGS
    ticks_per_sec = CSC_WHEEL_TICKS_PER_SEC if is_csc else WHEEL_TICKS_PER_SEC

    queue: asyncio.Queue[bytes | None] = asyncio.Queue(maxsize=NOTIFY_QUEUE_MAXSIZE)
    state = CPSMonitorState(wheel_circ_m=WHEEL_CIRC_M, wheel_ticks_per_sec=ticks_per_sec)
    active_handle: int | None = None

    def on_notify(char: BleakGATTCharacteristic, data: bytearray) -> None:
        nonlocal active_handle
        if active_handle is None:
            active_handle = char.handle
        elif char.handle != active_handle:
            return
        if not queue.full():
            queue.put_nowait(bytes(data))

    meas_chars = _find_service_characteristics(
        client,
        svc_uuid,
        meas_uuid,
        required_prop="notify",
        strict_prop=True,
    )
    if not meas_chars:
        raise BleakError(f"Notifiable characteristic {meas_uuid} not found in {svc_uuid}")

    if duration is None:
        print(f"Subscribing to {meas_label} (waiting for {REQUIRED_PACKETS} live packets)...")
    else:
        print(f"Subscribing to {meas_label} (monitoring for {duration}s)...")
    subscribed: list[BleakGATTCharacteristic] = []
    last_exc: Exception | None = None
    for char in meas_chars:
        try:
            await asyncio.wait_for(
                client.start_notify(char, on_notify),
                timeout=GATT_READ_TIMEOUT_SECONDS,
            )
            subscribed.append(char)
        except Exception as exc:
            last_exc = exc
    if not subscribed:
        if last_exc is not None:
            raise last_exc
        raise BleakError(f"Failed to subscribe to {meas_uuid}")

    disconnect_waiter: asyncio.Task[bool] | None = None
    if disconnected_event is not None:
        event = disconnected_event

        async def _watch_disconnect() -> bool:
            await event.wait()
            while queue.full():
                try:
                    queue.get_nowait()
                except asyncio.QueueEmpty:
                    break
            queue.put_nowait(None)
            return True

        disconnect_waiter = asyncio.create_task(_watch_disconnect())

    received = 0
    flags_ok = True
    dropped_mid_stream = False
    stalled_mid_stream = False
    loop = asyncio.get_running_loop()
    stream_budget = STREAM_DEADLINE_SECONDS if duration is None else float(duration)
    stream_deadline = loop.time() + stream_budget
    first_ts: float | None = None
    last_ts: float | None = None

    try:
        while duration is not None or received < REQUIRED_PACKETS:
            remaining_stream = stream_deadline - loop.time()
            if remaining_stream <= 0:
                break
            wait_budget = min(PACKET_TIMEOUT_SECONDS, remaining_stream)
            try:
                raw = await asyncio.wait_for(queue.get(), timeout=wait_budget)
            except asyncio.TimeoutError:
                if duration is not None and wait_budget < remaining_stream:
                    stalled_mid_stream = True
                break

            if raw is None:
                dropped_mid_stream = True
                break

            try:
                meas = decode_csc_measurement(raw) if is_csc else decode_cps_measurement(raw)
            except ValueError as exc:
                print(f"[WARN] Malformed {meas_label} packet ({raw.hex().upper()}): {exc}")
                continue

            now = loop.time()
            wall_ts = datetime.now().strftime("%H:%M:%S.%f")[:-3]
            dt_sec = 0.0 if last_ts is None else now - last_ts
            if first_ts is None:
                first_ts = now
            last_ts = now
            received += 1
            metrics = state.update(meas)
            notes: list[str] = []
            if meas.flags != expected_flags:
                flags_ok = False
                if is_csc:
                    notes.append(
                        f"[WARN: Flags=0x{meas.flags:02X}, expected 0x{expected_flags:02X}]"
                    )
                else:
                    notes.append(
                        f"[WARN: Flags=0x{meas.flags:04X}, expected 0x{expected_flags:04X}]"
                    )
            if not is_csc and meas.watts < 0:
                notes.append(f"[WARN: Watts={meas.watts}, expected 0..32767]")
            note_suffix = f" {' '.join(notes)}" if notes else ""

            pkt_label = (
                f"[{received}/{REQUIRED_PACKETS}]" if duration is None else f"[{received:3d}]"
            )
            if is_csc:
                print(
                    f"  {pkt_label} {wall_ts} (+{dt_sec:.3f}s) | "
                    f"Cadence: {metrics.cadence_rpm:5.1f} RPM | "
                    f"Speed: {metrics.speed_mph:5.2f} mph ({metrics.speed_kmh:5.2f} km/h) | "
                    f"Dist: {metrics.distance_mi:5.3f} mi ({metrics.distance_km:5.3f} km)"
                    f"{note_suffix}"
                )
            else:
                print(
                    f"  {pkt_label} {wall_ts} (+{dt_sec:.3f}s) | "
                    f"Power: {meas.watts:4d} W | "
                    f"Cadence: {metrics.cadence_rpm:5.1f} RPM | "
                    f"Speed: {metrics.speed_mph:5.2f} mph ({metrics.speed_kmh:5.2f} km/h) | "
                    f"Dist: {metrics.distance_mi:5.3f} mi ({metrics.distance_km:5.3f} km)"
                    f"{note_suffix}"
                )
    finally:
        if disconnect_waiter is not None:
            disconnect_waiter.cancel()
            try:
                await disconnect_waiter
            except asyncio.CancelledError:
                pass
        if getattr(client, "is_connected", True) and not dropped_mid_stream:
            for char in subscribed:
                try:
                    await asyncio.wait_for(
                        client.stop_notify(char),
                        timeout=STOP_NOTIFY_TIMEOUT_SECONDS,
                    )
                except Exception:
                    pass

    if dropped_mid_stream and (duration is not None or received < REQUIRED_PACKETS):
        if duration is None:
            print(
                "[WARN] Peripheral disconnected mid-stream "
                f"after {received}/{REQUIRED_PACKETS} packets."
            )
        else:
            print(f"[WARN] Peripheral disconnected mid-stream after {received} packets.")
    elif stalled_mid_stream and received > 0:
        print(
            f"[WARN] No {meas_label} packets received for {PACKET_TIMEOUT_SECONDS:.0f}s "
            f"(stream stalled after {received} packets)."
        )

    if received >= 2 and first_ts is not None and last_ts is not None:
        elapsed = last_ts - first_ts
        if elapsed >= 1e-3:
            hz = (received - 1) / elapsed
            if 0.5 <= hz <= 2.0:
                print(f"[PASS] Telemetry Rate: {hz:.2f} Hz (expected ~1.0 Hz)")
            else:
                print(f"[WARN] Telemetry Rate: {hz:.2f} Hz (expected ~1.0 Hz)")
        else:
            print("[WARN] Telemetry Rate: burst (<1 ms elapsed; expected ~1.0 Hz)")

    stream_healthy = not dropped_mid_stream and not stalled_mid_stream
    return received, flags_ok, stream_healthy


def _select_target(
    scan: ScanResult,
    failed_addrs: set[str],
    retry: bool = False,
    target_mode: str = "auto",
) -> tuple[BLEDevice, bool, str, bool, Literal["cps", "csc"]] | None:
    """Pick Bridge (CPS or CSC) or Console from a scan, print selection, and validate address."""
    target: BLEDevice | None = None
    is_bridge = False
    profile: Literal["cps", "csc"] = "cps"

    if target_mode == "cps":
        target = scan.cps_bridge
        is_bridge = True
        profile = "cps"
    elif target_mode == "csc":
        target = scan.csc_bridge
        is_bridge = True
        profile = "csc"
    elif target_mode == "console":
        fresh = [c for c in scan.console_candidates if c.address not in failed_addrs]
        target = fresh[-1] if fresh else scan.console
        is_bridge = False
        profile = "cps"
    else:
        if scan.cps_bridge is not None:
            target = scan.cps_bridge
            is_bridge = True
            profile = "cps"
        elif scan.csc_bridge is not None:
            target = scan.csc_bridge
            is_bridge = True
            profile = "csc"
        elif scan.console is not None:
            fresh = [c for c in scan.console_candidates if c.address not in failed_addrs]
            target = fresh[-1] if fresh else scan.console
            is_bridge = False
            profile = "cps"

    if target is None:
        print_missing_checklist()
        return None

    if is_bridge:
        role_label = "CSC Bridge (End-to-End)" if profile == "csc" else "CPS Bridge (End-to-End)"
        default_name = CSC_BRIDGE_NAME if profile == "csc" else CPS_BRIDGE_NAME
    else:
        role_label = "Console (Direct Isolation)"
        default_name = CONSOLE_NAME
    target_name = target.name or default_name
    prefix = "Target re-selected" if retry else "Target selected"
    print(f"{prefix}: {target_name} [{role_label}]")
    addr_ok = _check_address(target, is_bridge=is_bridge)
    return target, is_bridge, target_name, addr_ok, profile


def _build_bleak_client(
    target: BLEDevice,
    on_disconnect: Callable[[BleakClient], None],
) -> BleakClient:
    """Construct a BleakClient with WinRT scan-only fallback safety.

    Note: Do not set `use_cached_services=False` on WinRT; bleak's WinRT backend can invoke
    `get_gatt_services_async` twice in `get_services()`, and forcing UNCACHED service
    discovery sends overlapping ATT requests that stall Android/ESP32 peripherals
    (individual characteristic reads already default to UNCACHED on WinRT).
    """
    winrt_opts: dict[str, Any] = {}
    target_or_addr: BLEDevice | str = target

    if not _has_complete_winrt_details(target):
        addr_kind, _ = inspect_address_type(target)
        winrt_addr_type: Literal["public", "random"] | None = None
        if addr_kind == "public":
            winrt_addr_type = "public"
        elif addr_kind in ("rpa", "random"):
            winrt_addr_type = "random"
        if winrt_addr_type is not None:
            winrt_opts["address_type"] = winrt_addr_type
        target_or_addr = target.address

    return BleakClient(
        target_or_addr,
        disconnected_callback=on_disconnect,
        timeout=CONNECT_TIMEOUT_SECONDS,
        winrt=winrt_opts,  # type: ignore[arg-type]
    )


async def _connect_and_inspect(
    target: BLEDevice,
    target_name: str,
    is_bridge: bool,
    duration: int | None = None,
    profile: Literal["cps", "csc"] = "cps",
) -> tuple[bool, int, bool, bool]:
    """Connect with bounded timeouts, validate GATT + live packets, and always release slot."""
    disconnected_event = asyncio.Event()

    def on_disconnect(_client: BleakClient) -> None:
        disconnected_event.set()

    client = _build_bleak_client(target, on_disconnect)
    connected = False
    try:
        print(f"Connecting to {target_name}...")
        await asyncio.wait_for(client.connect(), timeout=CONNECT_TIMEOUT_SECONDS)
        connected = True
        print(f"[PASS] Connected to {target_name} (slot will auto-release)")
        gatt_ok = await _validate_gatt(client, is_bridge=is_bridge, profile=profile)
        packets = 0
        flags_ok = True
        stream_healthy = True
        if gatt_ok:
            packets, flags_ok, stream_healthy = await _verify_live_packets(
                client,
                disconnected_event,
                duration=duration,
                profile=profile,
            )
        return gatt_ok, packets, flags_ok, stream_healthy
    finally:
        if connected or getattr(client, "is_connected", False):
            try:
                was_already_disconnected = disconnected_event.is_set()
                await asyncio.wait_for(client.disconnect(), timeout=DISCONNECT_TIMEOUT_SECONDS)
                if was_already_disconnected:
                    print(f"[INFO] Connection already closed by {target_name}")
                else:
                    print(f"[PASS] Disconnected cleanly from {target_name} (BLE slot released)")
            except Exception as disc_exc:
                print(
                    f"[WARN] Disconnect cleanup warning for {target_name}: "
                    f"{type(disc_exc).__name__}: {disc_exc}"
                )


def _format_exc(exc: BaseException) -> str:
    """Format an exception with its type name and non-empty message."""
    msg = str(exc)
    return f"{type(exc).__name__}: {msg}" if msg else type(exc).__name__


async def _safe_discover_targets(
    scan_timeout: float,
    target_mode: str = "auto",
) -> ScanResult | None:
    """Run BLE discovery and report adapter-off/OS radio errors cleanly."""
    try:
        return await discover_targets(scan_timeout, target_mode=target_mode)
    except (BleakError, OSError) as exc:
        print(f"[FAIL] BLE scanner error: {_format_exc(exc)}")
        print("Next Action: Confirm Bluetooth is ON on your Windows 11, macOS, or Linux host.")
        return None


async def _probe_single_target(
    scan: ScanResult,
    target_mode: str,
    duration: int | None,
    any_bridge_found: bool = False,
    explicit_target: bool = False,
) -> int:
    """Validate a single selected target (with 1 retry on transient handshake error)."""
    failed_addrs: set[str] = set()
    selected = _select_target(scan, failed_addrs, target_mode=target_mode)
    if selected is None:
        return 1
    target, is_bridge, target_name, addr_ok, profile = selected

    gatt_ok = False
    packets = 0
    flags_ok = True
    stream_healthy = True
    max_attempts = 2

    for attempt in range(1, max_attempts + 1):
        gatt_ok = False
        packets = 0
        flags_ok = True
        stream_healthy = True
        try:
            gatt_ok, packets, flags_ok, stream_healthy = await _connect_and_inspect(
                target,
                target_name=target_name,
                is_bridge=is_bridge,
                duration=duration,
                profile=profile,
            )
            break
        except (asyncio.TimeoutError, TimeoutError, BleakError, EOFError) as exc:
            detail = _format_exc(exc)
            if attempt < max_attempts:
                failed_addrs.add(target.address)
                print(
                    f"[WARN] BLE handshake with {target_name} ({target.address}) "
                    f"interrupted ({detail}); waiting {RETRY_BACKOFF_SECONDS:.0f}s, "
                    "re-scanning, and retrying..."
                )
                await asyncio.sleep(RETRY_BACKOFF_SECONDS)
                retry_scan = await _safe_discover_targets(
                    min(SCAN_TIMEOUT_SECONDS, RETRY_SCAN_TIMEOUT_SECONDS),
                    target_mode=target_mode,
                )
                if retry_scan is None:
                    return 1
                selected = _select_target(
                    retry_scan, failed_addrs, retry=True, target_mode=target_mode
                )
                if selected is None:
                    return 1
                target, is_bridge, target_name, addr_ok, profile = selected
                continue

            print(f"[FAIL] BLE connection error: {detail}")
            if is_bridge:
                print(
                    f"Next Action: {target_name} may have all 2 BLE slots occupied, "
                    "or moved out of range."
                )
            else:
                print(
                    f"Next Action: {CONSOLE_NAME} failed during BLE/GATT handshake "
                    "(transient Windows/Android BLE stall, 2-slot limit, or RPA rotation). "
                    "Re-run velospark_probe.py; if it persists, toggle Bluetooth on the console."
                )
            return 1
        except Exception as exc:
            print(f"[FAIL] BLE connection error: {_format_exc(exc)}")
            return 1

    print()
    if not gatt_ok or not addr_ok:
        print(f"VERDICT: FAIL — {target_name} failed GATT/address validation.")
        return 1

    meas_label = "0x2A5B" if profile == "csc" else "0x2A63"
    expected_flags = EXPECTED_CSC_FLAGS if profile == "csc" else EXPECTED_CPS_FLAGS
    if packets == 0:
        if is_bridge:
            print(
                f"VERDICT: FAIL — {target_name} is advertising, but no live {meas_label} "
                "packets arrived from upstream."
            )
            print(
                "Next Action: Unplug bridges and re-run velospark_probe.py -t console "
                f"to test {CONSOLE_NAME} directly."
            )
        else:
            print(
                f"VERDICT: FAIL — {CONSOLE_NAME} connected, but sent no live {meas_label} packets."
            )
            print("Next Action: Confirm console is awake and VeloSparkService is active.")
        return 1

    if duration is None and packets < REQUIRED_PACKETS:
        print(
            f"VERDICT: FAIL — Received only {packets}/{REQUIRED_PACKETS} packets "
            f"before timeout ({PACKET_TIMEOUT_SECONDS:.0f}s idle / "
            f"{STREAM_DEADLINE_SECONDS:.0f}s max)."
        )
        return 1

    if duration is not None and not stream_healthy:
        print(
            f"VERDICT: FAIL — {target_name} stream interrupted early "
            f"({packets} packets received before disconnect/stall during {duration}s window)."
        )
        return 1

    if not flags_ok:
        pkt_summary = (
            f"{packets}/{REQUIRED_PACKETS} packets" if duration is None else f"{packets} packets"
        )
        flags_hex = f"0x{expected_flags:02X}" if profile == "csc" else f"0x{expected_flags:04X}"
        print(f"VERDICT: FAIL — Received {pkt_summary}, but Flags != {flags_hex}.")
        return 1

    if duration is None:
        summary = f"{packets}/{REQUIRED_PACKETS} packets verified"
    else:
        summary = f"{packets} packets received over {duration}s"

    if is_bridge:
        print(
            f"VERDICT: PASS — {target_name} healthy end-to-end "
            f"({summary}). Ready to pair watch/apps."
        )
    elif explicit_target:
        print(f"VERDICT: PASS — {CONSOLE_NAME} healthy ({summary}).")
    elif any_bridge_found:
        print(
            f"VERDICT: PASS — {CONSOLE_NAME} healthy ({summary}). "
            "2nd console slot available (only 1 bridge detected)."
        )
    else:
        print(
            f"VERDICT: PASS — {CONSOLE_NAME} healthy ({summary}). "
            "No bridges detected; check Bridge USB power."
        )
    return 0


async def run_probe(duration: int | None = None, target_mode: str = "auto") -> int:
    """Execute the VeloSpark diagnostic workflow and return exit code."""
    if target_mode == "cps":
        scan_desc = f"{CPS_BRIDGE_NAME} (0x1818)"
    elif target_mode == "csc":
        scan_desc = f"{CSC_BRIDGE_NAME} (0x1816)"
    elif target_mode == "console":
        scan_desc = f"{CONSOLE_NAME} (0x1818)"
    else:
        scan_desc = (
            f"{CPS_BRIDGE_NAME} (0x1818), {CSC_BRIDGE_NAME} (0x1816), and {CONSOLE_NAME} (0x1818)"
        )
    print(f"VeloSpark Probe: scanning for {scan_desc}...")
    scan = await _safe_discover_targets(SCAN_TIMEOUT_SECONDS, target_mode=target_mode)
    if scan is None:
        return 1

    any_bridge_found = scan.cps_bridge is not None or scan.csc_bridge is not None
    if target_mode == "auto":
        targets_to_probe: list[tuple[str, str]] = []
        if scan.cps_bridge is not None:
            targets_to_probe.append(("cps", CPS_BRIDGE_NAME))
        if scan.csc_bridge is not None:
            targets_to_probe.append(("csc", CSC_BRIDGE_NAME))
        if scan.console is not None and len(targets_to_probe) < 2:
            targets_to_probe.append(("console", CONSOLE_NAME))

        if not targets_to_probe:
            print_missing_checklist()
            return 1

        results: list[tuple[str, int]] = []
        for idx, (mode, label) in enumerate(targets_to_probe):
            if idx > 0:
                print()
            rc = await _probe_single_target(
                scan,
                mode,
                duration=None,
                any_bridge_found=any_bridge_found,
                explicit_target=False,
            )
            results.append((label, rc))

        if len(results) > 1:
            print()
            passed = [label for label, rc in results if rc == 0]
            failed = [label for label, rc in results if rc != 0]
            if not failed:
                print(f"OVERALL VERDICT: PASS — {' and '.join(passed)} healthy.")
            else:
                summary_parts = []
                if passed:
                    summary_parts.append(f"PASS: {', '.join(passed)}")
                summary_parts.append(f"FAIL: {', '.join(failed)}")
                print(f"OVERALL VERDICT: FAIL — {'; '.join(summary_parts)}.")
        return 0 if all(rc == 0 for _, rc in results) else 1

    return await _probe_single_target(
        scan,
        target_mode,
        duration=duration,
        any_bridge_found=any_bridge_found,
        explicit_target=True,
    )


def _parse_duration(value: str) -> int:
    """Validate that --duration is an integer in MIN_DURATION_SECONDS..MAX_DURATION_SECONDS."""
    try:
        seconds = int(value)
    except ValueError as exc:
        raise argparse.ArgumentTypeError(
            f"invalid duration {value!r}; expected an integer between "
            f"{MIN_DURATION_SECONDS} and {MAX_DURATION_SECONDS} seconds"
        ) from exc
    if not MIN_DURATION_SECONDS <= seconds <= MAX_DURATION_SECONDS:
        raise argparse.ArgumentTypeError(
            f"duration {seconds} out of range; expected "
            f"{MIN_DURATION_SECONDS}..{MAX_DURATION_SECONDS} seconds"
        )
    return seconds


class _ProbeArgumentParser(argparse.ArgumentParser):
    """ArgumentParser that formats CLI errors consistently and exits with code 1."""

    def error(self, message: str) -> NoReturn:
        print(f"[FAIL] {message}")
        raise SystemExit(1)


def _build_arg_parser() -> _ProbeArgumentParser:
    """Build the VeloSpark Probe CLI argument parser."""
    parser = _ProbeArgumentParser(
        prog="velospark_probe.py",
        description=(
            "BLE diagnostic tool for VeloSparkP (CPS), VeloSparkS (CSC), and VeloSpark (Console). "
            f"Defaults to validating {REQUIRED_PACKETS} live packets with zero arguments."
        ),
        epilog="Exit codes: 0 = pass, 1 = fail, 130 = Ctrl+C.",
    )
    parser.add_argument(
        "-t",
        "--target",
        choices=("auto", "cps", "csc", "console"),
        default="auto",
        help=(
            "Target to probe: auto (default with no -d, checks all discovered bridges/console), "
            "cps (VeloSparkP), csc (VeloSparkS), or console (VeloSpark). "
            "Required (cps, csc, or console) when -d/--duration is set."
        ),
    )
    parser.add_argument(
        "-d",
        "--duration",
        type=_parse_duration,
        default=None,
        metavar="SECONDS",
        help=(
            f"Monitor live telemetry for SECONDS ({MIN_DURATION_SECONDS}.."
            f"{MAX_DURATION_SECONDS}) instead of stopping after {REQUIRED_PACKETS} packets. "
            "Requires -t cps|csc|console. Holds 1 BLE client slot until done or Ctrl+C."
        ),
    )
    return parser


def main(argv: Sequence[str] | None = None) -> int:
    """Run the VeloSpark Probe CLI."""
    reconfigure = getattr(sys.stdout, "reconfigure", None)
    if callable(reconfigure):
        try:
            reconfigure(line_buffering=True)
        except Exception:
            pass

    args = list(sys.argv[1:] if argv is None else argv)
    parser = _build_arg_parser()
    try:
        parsed = parser.parse_args(args)
        if parsed.duration is not None and parsed.target == "auto":
            parser.error("--duration/-d requires --target/-t (cps, csc, or console)")
    except SystemExit as exc:
        return exc.code if isinstance(exc.code, int) else 1

    try:
        return asyncio.run(run_probe(duration=parsed.duration, target_mode=parsed.target))
    except KeyboardInterrupt:
        print("\n[INFO] Interrupted by user.")
        return 130


if __name__ == "__main__":
    sys.exit(main())
