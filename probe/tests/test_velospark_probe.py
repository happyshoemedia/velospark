"""Offline unit tests for VeloSpark Probe (velospark_probe.py)."""

from __future__ import annotations

import asyncio
import contextlib
import io
import struct
import unittest
from collections.abc import Callable
from dataclasses import dataclass
from typing import Any, ClassVar, NamedTuple
from unittest.mock import AsyncMock, patch

from bleak.backends.device import BLEDevice
from bleak.backends.scanner import AdvertisementData
from bleak.exc import BleakError

import velospark_probe as probe

_REAL_SLEEP = asyncio.sleep


def _encode_cps(
    watts: int,
    wheel_revs: int,
    wheel_time_2048: int,
    crank_revs: int,
    crank_time_1024: int,
    flags: int = probe.EXPECTED_CPS_FLAGS,
) -> bytes:
    """Build a 14-byte Little-Endian 0x2A63 payload matching Service & Bridge."""
    return struct.pack(
        "<HhIHHH",
        flags & 0xFFFF,
        watts,
        wheel_revs & 0xFFFFFFFF,
        wheel_time_2048 & 0xFFFF,
        crank_revs & 0xFFFF,
        crank_time_1024 & 0xFFFF,
    )


class _WinRTAdvArgs:
    def __init__(self, bluetooth_address: int, bluetooth_address_type: Any) -> None:
        self.bluetooth_address = bluetooth_address
        self.bluetooth_address_type = bluetooth_address_type


class _RawAdvData(NamedTuple):
    adv: _WinRTAdvArgs | None
    scan: _WinRTAdvArgs | None


@dataclass
class _FakeChar:
    uuid: str
    handle: int
    properties: list[str]


@dataclass
class _FakeService:
    uuid: str
    characteristics: list[_FakeChar]


class _FakeScanner:
    """Controllable async context-manager replacement for BleakScanner."""

    scripted_events: ClassVar[list[tuple[float, BLEDevice, AdvertisementData]]] = []

    def __init__(self, detection_callback: Callable[[BLEDevice, AdvertisementData], None]) -> None:
        self._cb = detection_callback
        self._task: asyncio.Task[None] | None = None

    async def __aenter__(self) -> _FakeScanner:
        events = list(self.scripted_events)

        async def _emit() -> None:
            for delay, dev, adv in events:
                if delay > 0:
                    await _REAL_SLEEP(delay)
                self._cb(dev, adv)

        self._task = asyncio.create_task(_emit())
        return self

    async def __aexit__(self, exc_type: Any, exc: Any, tb: Any) -> None:
        if self._task is not None:
            self._task.cancel()
            with contextlib.suppress(asyncio.CancelledError):
                await self._task


def _make_adv(name: str | None, uuids: list[str]) -> AdvertisementData:
    return AdvertisementData(
        local_name=name,
        manufacturer_data={},
        service_data={},
        service_uuids=uuids,
        tx_power=None,
        rssi=-55,
        platform_data=(),
    )


def _bluez_device(address: str, name: str | None, addr_type: str) -> BLEDevice:
    return BLEDevice(
        address,
        name,
        {
            "path": f"/org/bluez/hci0/dev_{address.replace(':', '_')}",
            "props": {"AddressType": addr_type},
        },
    )


class TestDecodeCPSMeasurement(unittest.TestCase):
    """Tests for 0x2A63 Little-Endian binary packet decoding and bounds validation."""

    def test_standard_14_byte_payload(self) -> None:
        pkt = _encode_cps(
            watts=215,
            wheel_revs=123456,
            wheel_time_2048=40960,
            crank_revs=900,
            crank_time_1024=20480,
        )
        self.assertEqual(len(pkt), 14)
        meas = probe.decode_cps_measurement(memoryview(pkt))
        self.assertEqual(meas.flags, 0x0030)
        self.assertEqual(meas.watts, 215)
        self.assertEqual(meas.wheel_revs, 123456)
        self.assertEqual(meas.wheel_time_ticks, 40960)
        self.assertEqual(meas.crank_revs, 900)
        self.assertEqual(meas.crank_time_1024, 20480)

    def test_power_only_4_byte_payload_and_signed_watts(self) -> None:
        pkt = struct.pack("<Hh", 0x0000, -5)
        meas = probe.decode_cps_measurement(pkt)
        self.assertEqual(meas.flags, 0)
        self.assertEqual(meas.watts, -5)
        self.assertIsNone(meas.wheel_revs)
        self.assertIsNone(meas.crank_revs)

    def test_optional_preceding_and_trailing_fields(self) -> None:
        # Flags: Balance (1B) + Torque (2B) + Wheel (6B) + Crank (4B) + Energy (2B)
        flags = 0x0001 | 0x0004 | 0x0010 | 0x0020 | 0x0800
        pkt = struct.pack("<HhBHIHHHH", flags, 180, 100, 500, 42, 2048, 10, 1024, 999)
        meas = probe.decode_cps_measurement(pkt)
        self.assertEqual(meas.watts, 180)
        self.assertEqual(meas.wheel_revs, 42)
        self.assertEqual(meas.crank_revs, 10)

        # Truncate trailing Accumulated Energy by 1 byte -> must raise ValueError
        with self.assertRaises(ValueError):
            probe.decode_cps_measurement(pkt[:-1])

    def test_truncated_packets_rejected(self) -> None:
        with self.assertRaises(ValueError):
            probe.decode_cps_measurement(b"\x30\x00\x00")  # < 4 bytes
        with self.assertRaises(ValueError):
            probe.decode_cps_measurement(struct.pack("<Hh", 0x0001, 100))  # missing balance byte
        with self.assertRaises(ValueError):
            probe.decode_cps_measurement(struct.pack("<HhB", 0x0005, 100, 50))  # missing torque
        with self.assertRaises(ValueError):
            probe.decode_cps_measurement(b"\x10\x00\x64\x00\x01\x02")  # truncated wheel data
        with self.assertRaises(ValueError):
            probe.decode_cps_measurement(b"\x30\x00\x64\x00" + b"\x00" * 8)  # truncated crank data


class TestCPSMonitorState(unittest.TestCase):
    """Tests for speed, distance, cadence integration, wrap-around, and counter resets."""

    def test_steady_state_integration_and_mapping_access(self) -> None:
        state = probe.CPSMonitorState()
        m1 = state.update(probe.CPSMeasurement(0x0030, 200, 1000, 2048, 500, 1024))
        self.assertEqual(m1.speed_mph, 0.0)
        self.assertEqual(m1.cadence_rpm, 0.0)
        self.assertEqual(m1.distance_km, 0.0)

        # +4 wheel revs over 2048 ticks (1.0 s) => 4 * 2.096 m/s = 8.384 m/s = 30.1824 km/h
        # +1.5 crank revs -> integer +3 revs over 2048 ticks (2.0 s) => 90.0 RPM
        m2 = state.update(probe.CPSMeasurement(0x0030, 200, 1004, 4096, 503, 3072))
        self.assertAlmostEqual(m2.speed_kmh, 8.384 * 3.6, places=4)
        self.assertAlmostEqual(m2["speed_mph"], 8.384 / probe.MPH_TO_MPS, places=4)
        self.assertAlmostEqual(m2.distance_km, (4 * 2.096) / 1000.0, places=6)
        self.assertAlmostEqual(m2.cadence_rpm, 90.0, places=4)
        with self.assertRaises(KeyError):
            _ = m2["nonexistent"]

    def test_uint32_and_uint16_rollover_accuracy(self) -> None:
        state = probe.CPSMonitorState()
        state.update(probe.CPSMeasurement(0x0030, 250, 0xFFFFFFFE, 0xFC00, 0xFFFE, 0xFC00))
        # +4 wheel revs across uint32 boundary, +2048 wheel ticks (1.0 s) across uint16 boundary
        # +3 crank revs across uint16 boundary, +2048 crank ticks (2.0 s) across uint16 boundary
        m2 = state.update(probe.CPSMeasurement(0x0030, 250, 0x00000002, 0x0400, 0x0001, 0x0400))
        self.assertAlmostEqual(m2.speed_kmh, 4 * 2.096 * 3.6, places=4)
        self.assertAlmostEqual(m2.distance_km, 4 * 2.096 / 1000.0, places=6)
        self.assertAlmostEqual(m2.cadence_rpm, 90.0, places=4)

    def test_upstream_counter_reset_does_not_spike(self) -> None:
        state = probe.CPSMonitorState()
        state.update(probe.CPSMeasurement(0x0030, 150, 500, 10000, 200, 5000))
        state.update(probe.CPSMeasurement(0x0030, 150, 505, 12048, 202, 6024))
        # Upstream service restarts -> wheel_revs drops to 1, crank_revs drops to 1
        m_reset = state.update(probe.CPSMeasurement(0x0030, 150, 1, 2048, 1, 1024))
        self.assertEqual(m_reset.speed_mph, 0.0)
        self.assertEqual(m_reset.distance_km, 0.0)
        self.assertEqual(m_reset.cadence_rpm, 0.0)


class TestAddressInspection(unittest.TestCase):
    """Tests for Public MAC, Rotating RPA, Static Random, NRPA, and WinRT/BlueZ details."""

    def test_bluez_address_classifications(self) -> None:
        pub = _bluez_device("AA:BB:CC:DD:EE:FF", "VeloSparkP", "public")
        self.assertEqual(probe.inspect_address_type(pub), ("public", "Public MAC"))

        rpa = _bluez_device("5A:11:22:33:44:55", "VeloSpark", "random")
        self.assertEqual(probe.inspect_address_type(rpa), ("rpa", "Rotating RPA"))

        static_rnd = _bluez_device("DA-11-22-33-44-55", "VeloSpark", "random")
        self.assertEqual(probe.inspect_address_type(static_rnd), ("random", "Static Random"))

        nrpa = _bluez_device("1A:11:22:33:44:55", "VeloSpark", "random")
        self.assertEqual(
            probe.inspect_address_type(nrpa), ("random", "Non-Resolvable Private (NRPA)")
        )

    def test_winrt_and_unknown_backends(self) -> None:
        win_pub = BLEDevice(
            "24:0A:C4:12:34:56", "VeloSparkP", _RawAdvData(_WinRTAdvArgs(1, 0), None)
        )
        self.assertEqual(probe.inspect_address_type(win_pub), ("public", "Public MAC"))

        # SCAN_RSP arrived before ADV_IND (adv=None, scan!=None)
        win_scan_only = BLEDevice(
            "62:11:22:33:44:55", "VeloSpark", _RawAdvData(None, _WinRTAdvArgs(2, 1))
        )
        self.assertFalse(probe._has_complete_winrt_details(win_scan_only))
        self.assertEqual(probe.inspect_address_type(win_scan_only), ("rpa", "Rotating RPA"))

        unknown = BLEDevice("00000000-1111-2222-3333-444444444444", "VeloSparkP", None)
        self.assertEqual(
            probe.inspect_address_type(unknown), ("unknown", "Unavailable from OS backend")
        )


class TestDecodeCSCMeasurement(unittest.TestCase):
    """Unit tests for 0x2A5B CSC Measurement decoding and 1/1024 s speed calculation."""

    def test_standard_11_byte_csc_payload(self) -> None:
        raw = struct.pack("<BIHHH", 0x03, 1234, 2048, 56, 1024)
        meas = probe.decode_csc_measurement(raw)
        self.assertEqual(meas.flags, 0x03)
        self.assertEqual(meas.wheel_revs, 1234)
        self.assertEqual(meas.wheel_time_ticks, 2048)
        self.assertEqual(meas.crank_revs, 56)
        self.assertEqual(meas.crank_time_1024, 1024)

    def test_csc_monitor_state_1024hz_speed(self) -> None:
        state = probe.CPSMonitorState(wheel_circ_m=2.096, wheel_ticks_per_sec=1024.0)
        p1 = probe.decode_csc_measurement(struct.pack("<BIHHH", 0x03, 100, 1024, 10, 1024))
        p2 = probe.decode_csc_measurement(struct.pack("<BIHHH", 0x03, 104, 2048, 12, 2048))
        state.update(p1)
        m2 = state.update(p2)
        self.assertAlmostEqual(m2.speed_kmh, 4 * 2.096 * 3.6, places=4)
        self.assertAlmostEqual(m2.cadence_rpm, 120.0, places=2)

    def test_truncated_csc_packets_rejected(self) -> None:
        for bad in (b"", b"\x01\x00\x00", b"\x02\x00\x00"):
            with self.assertRaises(ValueError):
                probe.decode_csc_measurement(bad)


class TestAsyncProbeWorkflows(unittest.IsolatedAsyncioTestCase):
    """Async tests for BLE discovery, GATT validation, live stream handling, and retries."""

    async def test_discover_targets_yields_when_both_found_and_waits_for_winrt_adv(self) -> None:
        console_dev = _bluez_device("5A:00:00:00:00:01", "VeloSpark", "random")
        bridge_scan_only = BLEDevice(
            "24:0A:C4:00:00:01",
            "VeloSparkP",
            _RawAdvData(None, _WinRTAdvArgs(123, 0)),
        )
        bridge_complete = BLEDevice(
            "24:0A:C4:00:00:01",
            "VeloSparkP",
            _RawAdvData(_WinRTAdvArgs(123, 0), _WinRTAdvArgs(123, 0)),
        )
        noise_dev = _bluez_device("11:22:33:44:55:66", "SmartTV", "public")

        _FakeScanner.scripted_events = [
            (0.0, noise_dev, _make_adv("SmartTV", ["0000180f-0000-1000-8000-00805f9b34fb"])),
            (0.01, console_dev, _make_adv("VeloSpark", ["1818"])),
            (0.02, bridge_scan_only, _make_adv("VeloSparkP", [probe.CPS_SVC])),
            (0.03, bridge_complete, _make_adv("VeloSparkP", [probe.CPS_SVC])),
        ]

        sleep_mock = AsyncMock()
        with (
            patch.object(probe, "BleakScanner", _FakeScanner),
            patch("velospark_probe.asyncio.sleep", sleep_mock),
            contextlib.redirect_stdout(io.StringIO()),
        ):
            res = await probe.discover_targets(scan_timeout=2.0)

        self.assertIs(res.cps_bridge, bridge_complete)
        self.assertIs(res.console, console_dev)
        sleep_mock.assert_awaited_once_with(probe.BRIDGE_YIELD_SECONDS)

    async def test_validate_gatt_bridge_vs_console_and_edge_cases(self) -> None:
        cps_chars_ok = [
            _FakeChar(probe.CPS_MEAS, 10, ["read", "notify"]),
            _FakeChar(probe.SENSOR_LOC, 12, ["read"]),
            _FakeChar(probe.CPS_FEAT, 14, ["read"]),
        ]
        bridge_services = [
            _FakeService(probe.CPS_SVC, cps_chars_ok),
            _FakeService(probe.BATTERY_SVC, [_FakeChar(probe.BATTERY_LEVEL, 20, ["read"])]),
            _FakeService(
                probe.DEVICE_INFO_SVC,
                [
                    _FakeChar(probe.MANUFACTURER_NAME, 30, ["read"]),
                    _FakeChar(probe.MODEL_NUMBER, 32, ["read"]),
                ],
            ),
        ]

        client = AsyncMock()
        client.services = bridge_services

        async def _read_ok(char: _FakeChar) -> bytearray:
            if char.uuid == probe.SENSOR_LOC:
                return bytearray([0x05])
            if char.uuid == probe.BATTERY_LEVEL:
                return bytearray([100])
            if char.uuid == probe.MANUFACTURER_NAME:
                return bytearray(b"VeloSpark")
            if char.uuid == probe.MODEL_NUMBER:
                return bytearray(b"VeloSpark Bridge CPS")
            return bytearray(struct.pack("<I", 0x0000000C))

        client.read_gatt_char.side_effect = _read_ok
        with contextlib.redirect_stdout(io.StringIO()):
            self.assertTrue(await probe._validate_gatt(client, is_bridge=True))

        # Bridge with empty 0x180F / 0x180A (missing 0x2A19 / 0x2A29 / 0x2A24) must fail
        client.services = [
            _FakeService(probe.CPS_SVC, cps_chars_ok),
            _FakeService(probe.BATTERY_SVC, []),
            _FakeService(probe.DEVICE_INFO_SVC, []),
        ]
        with contextlib.redirect_stdout(io.StringIO()):
            self.assertFalse(await probe._validate_gatt(client, is_bridge=True))

        # Bridge missing 0x180F/0x180A must fail
        client.services = [_FakeService(probe.CPS_SVC, cps_chars_ok)]
        with contextlib.redirect_stdout(io.StringIO()):
            self.assertFalse(await probe._validate_gatt(client, is_bridge=True))
            # Console allows omitting 0x180F/0x180A
            self.assertTrue(await probe._validate_gatt(client, is_bridge=False))

        # Empty 0x2A5D payload must fail cleanly without formatting -1 as 0x-1
        async def _read_empty_loc(char: _FakeChar) -> bytearray:
            if char.uuid == probe.SENSOR_LOC:
                return bytearray()
            return bytearray(struct.pack("<I", 0x0000000C))

        client.read_gatt_char.side_effect = _read_empty_loc
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            self.assertFalse(await probe._validate_gatt(client, is_bridge=False))
        self.assertIn("Invalid length (0 bytes)", buf.getvalue())
        self.assertNotIn("0x-1", buf.getvalue())

        # Missing notify property on 0x2A63 must fail cleanly inside _validate_gatt
        client.services = [
            _FakeService(
                probe.CPS_SVC,
                [
                    _FakeChar(probe.CPS_MEAS, 10, ["read"]),
                    _FakeChar(probe.SENSOR_LOC, 12, ["read"]),
                    _FakeChar(probe.CPS_FEAT, 14, ["read"]),
                ],
            )
        ]
        client.read_gatt_char.side_effect = _read_ok
        with contextlib.redirect_stdout(io.StringIO()):
            self.assertFalse(await probe._validate_gatt(client, is_bridge=False))

    async def test_verify_live_packets_bounds_malformed_flood_and_midstream_disconnect(
        self,
    ) -> None:
        meas_char = _FakeChar(probe.CPS_MEAS, 10, ["notify"])
        client = AsyncMock()
        client.is_connected = True
        client.services = [_FakeService(probe.CPS_SVC, [meas_char])]

        bg_tasks: list[asyncio.Task[None]] = []

        # 1. Malformed flood terminates cleanly at STREAM_DEADLINE_SECONDS
        async def _start_malformed(_char: _FakeChar, cb: Callable[[Any, bytearray], None]) -> None:
            async def _spam() -> None:
                for _ in range(10):
                    cb(meas_char, bytearray(b"\x01\x02"))
                    await asyncio.sleep(0.02)

            bg_tasks.append(asyncio.create_task(_spam()))

        client.start_notify.side_effect = _start_malformed
        with (
            patch.object(probe, "STREAM_DEADLINE_SECONDS", 0.08),
            patch.object(probe, "PACKET_TIMEOUT_SECONDS", 0.5),
            contextlib.redirect_stdout(io.StringIO()),
        ):
            count, flags_ok, _ = await probe._verify_live_packets(client)
        self.assertEqual(count, 0)
        self.assertTrue(flags_ok)
        client.stop_notify.assert_awaited_once()

        # 2. Mid-stream disconnect wakes immediately without waiting PACKET_TIMEOUT_SECONDS
        client.stop_notify.reset_mock()
        disc_event = asyncio.Event()

        async def _start_then_drop(_char: _FakeChar, cb: Callable[[Any, bytearray], None]) -> None:
            cb(meas_char, bytearray(_encode_cps(150, 10, 2048, 5, 1024)))

            async def _drop() -> None:
                await asyncio.sleep(0.01)
                client.is_connected = False
                disc_event.set()

            bg_tasks.append(asyncio.create_task(_drop()))

        client.start_notify.side_effect = _start_then_drop
        buf = io.StringIO()
        with (
            patch.object(probe, "PACKET_TIMEOUT_SECONDS", 5.0),
            contextlib.redirect_stdout(buf),
        ):
            count, _, stream_healthy = await probe._verify_live_packets(client, disc_event)
        self.assertEqual(count, 1)
        self.assertFalse(stream_healthy)
        self.assertIn("disconnected mid-stream", buf.getvalue())
        client.stop_notify.assert_not_awaited()
        for t in bg_tasks:
            t.cancel()
            with contextlib.suppress(asyncio.CancelledError):
                await t

    async def test_run_probe_retry_and_slot_release_guarantees(self) -> None:
        stale_rpa = _bluez_device("5A:00:00:00:00:AA", "VeloSpark", "random")
        fresh_rpa = _bluez_device("6B:00:00:00:00:BB", "VeloSpark", "random")
        meas_char = _FakeChar(probe.CPS_MEAS, 10, ["read", "notify"])
        cps_service = _FakeService(
            probe.CPS_SVC,
            [
                meas_char,
                _FakeChar(probe.SENSOR_LOC, 12, ["read"]),
                _FakeChar(probe.CPS_FEAT, 14, ["read"]),
            ],
        )

        created_clients: list[AsyncMock] = []

        def _client_factory(target_or_addr: Any, **_kwargs: Any) -> AsyncMock:
            c = AsyncMock()
            c.is_connected = False
            c.services = [cps_service]
            addr = (
                target_or_addr.address if isinstance(target_or_addr, BLEDevice) else target_or_addr
            )

            async def _connect() -> bool:
                if addr == stale_rpa.address:
                    raise BleakError("ATT handshake stalled")
                c.is_connected = True
                return True

            async def _disconnect() -> bool:
                c.is_connected = False
                return True

            async def _read(char: _FakeChar) -> bytearray:
                if char.uuid == probe.SENSOR_LOC:
                    return bytearray([0x05])
                return bytearray(struct.pack("<I", 0x0000000C))

            async def _start_notify(_char: _FakeChar, cb: Callable[[Any, bytearray], None]) -> None:
                for i in range(5):
                    cb(
                        meas_char,
                        bytearray(
                            _encode_cps(185, 100 + i * 3, (i + 1) * 2048, 50 + i, (i + 1) * 1024)
                        ),
                    )

            c.connect.side_effect = _connect
            c.disconnect.side_effect = _disconnect
            c.read_gatt_char.side_effect = _read
            c.start_notify.side_effect = _start_notify
            created_clients.append(c)
            return c

        scans = [
            probe.ScanResult(console=stale_rpa, console_candidates=[stale_rpa]),
            probe.ScanResult(console=fresh_rpa, console_candidates=[stale_rpa, fresh_rpa]),
        ]

        out = io.StringIO()
        with (
            patch.object(probe, "discover_targets", AsyncMock(side_effect=scans)),
            patch.object(probe, "BleakClient", side_effect=_client_factory),
            patch("velospark_probe.asyncio.sleep", AsyncMock()),
            contextlib.redirect_stdout(out),
        ):
            rc = await probe.run_probe()

        self.assertEqual(rc, 0)
        self.assertEqual(len(created_clients), 2)
        created_clients[0].disconnect.assert_not_awaited()
        created_clients[1].disconnect.assert_awaited_once()
        self.assertIn("VERDICT: PASS — VeloSpark healthy", out.getvalue())

    async def test_run_probe_handles_scanner_adapter_error_gracefully(self) -> None:
        out = io.StringIO()
        with (
            patch.object(
                probe,
                "discover_targets",
                AsyncMock(side_effect=BleakError("No powered Bluetooth adapter found")),
            ),
            contextlib.redirect_stdout(out),
        ):
            rc = await probe.run_probe()

        self.assertEqual(rc, 1)
        self.assertIn("[FAIL] BLE scanner error: BleakError:", out.getvalue())

    def test_winrt_scan_only_client_fallback_and_cli_arguments(self) -> None:
        win_scan_only = BLEDevice(
            "62:11:22:33:44:55", "VeloSparkS", _RawAdvData(None, _WinRTAdvArgs(2, 1))
        )
        with patch.object(probe, "BleakClient") as mock_cls:
            probe._build_bleak_client(win_scan_only, lambda _c: None)
        mock_cls.assert_called_once()
        call_args, call_kwargs = mock_cls.call_args
        self.assertEqual(call_args[0], "62:11:22:33:44:55")
        self.assertEqual(call_kwargs["winrt"], {"address_type": "random"})

        with contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(probe.main(["--help"]), 0)
            self.assertEqual(probe.main(["--bogus"]), 1)

        for bad_args in (
            ["-d", "0"],
            ["-d", "301"],
            ["--duration", "-5"],
            ["--duration", "abc"],
            ["--duration"],
            ["-d", "10"],
            ["-t", "auto", "-d", "10"],
        ):
            err_out = io.StringIO()
            with contextlib.redirect_stdout(err_out):
                self.assertEqual(probe.main(bad_args), 1)
            self.assertIn("[FAIL]", err_out.getvalue())

        for cli_args, expected_duration, expected_target in [
            ([], None, "auto"),
            (["-t", "cps", "-d", "1"], 1, "cps"),
            (["-t", "csc", "--duration", "300"], 300, "csc"),
            (["-t", "console", "-d", "10"], 10, "console"),
        ]:
            mock_run = AsyncMock(return_value=0)
            with patch.object(probe, "run_probe", mock_run):
                self.assertEqual(probe.main(cli_args), 0)
            mock_run.assert_awaited_once_with(
                duration=expected_duration, target_mode=expected_target
            )

        with (
            patch.object(probe, "run_probe", side_effect=KeyboardInterrupt),
            contextlib.redirect_stdout(io.StringIO()),
        ):
            self.assertEqual(probe.main([]), 130)

    def test_check_address_bridge_and_console_verdicts(self) -> None:
        bridge_pub = _bluez_device("24:0A:C4:00:00:01", "VeloSparkP", "public")
        bridge_rpa = _bluez_device("5A:00:00:00:00:01", "VeloSparkP", "random")
        console_pub = _bluez_device("24:0A:C4:00:00:02", "VeloSpark", "public")
        unknown_dev = BLEDevice("00000000-1111-2222-3333-444444444444", "VeloSparkP", None)

        with contextlib.redirect_stdout(io.StringIO()):
            self.assertTrue(probe._check_address(bridge_pub, is_bridge=True))
            self.assertFalse(probe._check_address(bridge_rpa, is_bridge=True))
            self.assertTrue(probe._check_address(unknown_dev, is_bridge=True))
            self.assertFalse(probe._check_address(console_pub, is_bridge=False))
            self.assertTrue(probe._check_address(unknown_dev, is_bridge=False))

    async def test_validate_gatt_missing_service_and_feature_location_mismatches(self) -> None:
        cps_chars_ok = [
            _FakeChar(probe.CPS_MEAS, 10, ["read", "notify"]),
            _FakeChar(probe.SENSOR_LOC, 12, ["read"]),
            _FakeChar(probe.CPS_FEAT, 14, ["read"]),
        ]
        client = AsyncMock()

        # Missing 0x1818 service entirely
        client.services = []
        with contextlib.redirect_stdout(io.StringIO()):
            self.assertFalse(await probe._validate_gatt(client, is_bridge=False))

        # 0x2A5D != 0x05 and 0x2A65 superset on Console (WARN) vs Bridge (FAIL)
        client.services = [
            _FakeService(probe.CPS_SVC, cps_chars_ok),
            _FakeService(probe.BATTERY_SVC, []),
            _FakeService(probe.DEVICE_INFO_SVC, []),
        ]

        async def _read_mismatch(char: _FakeChar) -> bytearray:
            if char.uuid == probe.SENSOR_LOC:
                return bytearray([0x0D])  # Rear Hub
            return bytearray(struct.pack("<I", 0x0000000D))  # 0x0C + Pedal Power Balance

        client.read_gatt_char.side_effect = _read_mismatch
        with contextlib.redirect_stdout(io.StringIO()):
            self.assertFalse(await probe._validate_gatt(client, is_bridge=True))
            self.assertTrue(await probe._validate_gatt(client, is_bridge=False))

        # 0x2A65 missing Wheel/Crank bits (0x00000000) and read error
        async def _read_missing_bits(char: _FakeChar) -> bytearray:
            if char.uuid == probe.SENSOR_LOC:
                return bytearray([0x05])
            return bytearray(struct.pack("<I", 0x00000000))

        client.read_gatt_char.side_effect = _read_missing_bits
        with contextlib.redirect_stdout(io.StringIO()):
            self.assertFalse(await probe._validate_gatt(client, is_bridge=False))

        client.read_gatt_char.side_effect = BleakError("GATT read failed")
        with contextlib.redirect_stdout(io.StringIO()):
            self.assertFalse(await probe._validate_gatt(client, is_bridge=False))

    async def test_verify_live_packets_happy_rate_flags_warn_and_queued_fifth_on_drop(self) -> None:
        meas_char = _FakeChar(probe.CPS_MEAS, 10, ["notify"])
        client = AsyncMock()
        client.is_connected = True
        client.services = [_FakeService(probe.CPS_SVC, [meas_char])]
        bg_tasks: list[asyncio.Task[None]] = []

        # 1. 5 packets at ~20 ms intervals -> flags_ok=False when flags != 0x0030
        async def _start_five_bad_flags(
            _char: _FakeChar, cb: Callable[[Any, bytearray], None]
        ) -> None:
            async def _emit() -> None:
                for i in range(5):
                    cb(
                        meas_char,
                        bytearray(
                            _encode_cps(
                                180,
                                10 + i * 2,
                                (i + 1) * 2048,
                                5 + i,
                                (i + 1) * 1024,
                                flags=0x0010,
                            )
                        ),
                    )
                    await asyncio.sleep(0.02)

            bg_tasks.append(asyncio.create_task(_emit()))

        client.start_notify.side_effect = _start_five_bad_flags
        bad_flags_out = io.StringIO()
        with contextlib.redirect_stdout(bad_flags_out):
            count, flags_ok, _ = await probe._verify_live_packets(client)
        self.assertEqual(count, 5)
        self.assertFalse(flags_ok)
        bad_flags_text = bad_flags_out.getvalue()
        self.assertNotIn("expected 0..32767", bad_flags_text)
        self.assertRegex(bad_flags_text, r"\[1/5\] \d{2}:\d{2}:\d{2}\.\d{3} \(\+0\.000s\) \|")
        self.assertRegex(bad_flags_text, r"\[2/5\] \d{2}:\d{2}:\d{2}\.\d{3} \(\+\d+\.\d{3}s\) \|")

        # 1b. Negative watts triggers a non-fatal warning while flags_ok remains True
        async def _start_five_negative_watts(
            _char: _FakeChar, cb: Callable[[Any, bytearray], None]
        ) -> None:
            for i in range(5):
                cb(
                    meas_char,
                    bytearray(_encode_cps(-15, 10 + i * 2, (i + 1) * 2048, 5 + i, (i + 1) * 1024)),
                )

        client.start_notify.side_effect = _start_five_negative_watts
        neg_watts_out = io.StringIO()
        with contextlib.redirect_stdout(neg_watts_out):
            count, flags_ok, _ = await probe._verify_live_packets(client)
        self.assertEqual(count, 5)
        self.assertTrue(flags_ok)
        self.assertIn("[WARN: Watts=-15, expected 0..32767]", neg_watts_out.getvalue())

        # 2. 5th packet queued right before disconnect_event.set() is still counted
        disc_event = asyncio.Event()

        async def _start_five_then_drop(
            _char: _FakeChar, cb: Callable[[Any, bytearray], None]
        ) -> None:
            for i in range(5):
                cb(
                    meas_char,
                    bytearray(_encode_cps(180, 10 + i * 2, (i + 1) * 2048, 5 + i, (i + 1) * 1024)),
                )
            disc_event.set()

        client.start_notify.side_effect = _start_five_then_drop
        with contextlib.redirect_stdout(io.StringIO()):
            count, flags_ok, _ = await probe._verify_live_packets(client, disc_event)
        self.assertEqual(count, 5)
        self.assertTrue(flags_ok)

        for t in bg_tasks:
            t.cancel()
            with contextlib.suppress(asyncio.CancelledError):
                await t

    async def test_run_probe_bridge_pass_zero_packets_and_not_found(self) -> None:
        # 1. Neither device found -> rc=1
        out = io.StringIO()
        with (
            patch.object(probe, "discover_targets", AsyncMock(return_value=probe.ScanResult())),
            contextlib.redirect_stdout(out),
        ):
            rc = await probe.run_probe()
        self.assertEqual(rc, 1)
        self.assertIn(
            "Neither VeloSparkP (0x1818), VeloSparkS (0x1816), nor VeloSpark (0x1818) found.",
            out.getvalue(),
        )

        # 2. Bridge end-to-end PASS -> rc=0, then 0 packets -> rc=1
        bridge_dev = _bluez_device("24:0A:C4:00:00:01", "VeloSparkP", "public")
        meas_char = _FakeChar(probe.CPS_MEAS, 10, ["read", "notify"])
        bridge_services = [
            _FakeService(
                probe.CPS_SVC,
                [
                    meas_char,
                    _FakeChar(probe.SENSOR_LOC, 12, ["read"]),
                    _FakeChar(probe.CPS_FEAT, 14, ["read"]),
                ],
            ),
            _FakeService(probe.BATTERY_SVC, [_FakeChar(probe.BATTERY_LEVEL, 20, ["read"])]),
            _FakeService(
                probe.DEVICE_INFO_SVC,
                [
                    _FakeChar(probe.MANUFACTURER_NAME, 30, ["read"]),
                    _FakeChar(probe.MODEL_NUMBER, 32, ["read"]),
                ],
            ),
        ]

        for emit_packets, expected_rc, expected_msg in [
            (True, 0, "VERDICT: PASS — VeloSparkP healthy"),
            (False, 1, "no live 0x2A63 packets arrived from upstream"),
        ]:

            def _make_client(
                _target: Any, should_emit: bool = emit_packets, **_kwargs: Any
            ) -> AsyncMock:
                c = AsyncMock()
                c.is_connected = False
                c.services = bridge_services

                async def _connect() -> bool:
                    c.is_connected = True
                    return True

                async def _disconnect() -> bool:
                    c.is_connected = False
                    return True

                async def _read(char: _FakeChar) -> bytearray:
                    if char.uuid == probe.SENSOR_LOC:
                        return bytearray([0x05])
                    if char.uuid == probe.BATTERY_LEVEL:
                        return bytearray([100])
                    if char.uuid == probe.MANUFACTURER_NAME:
                        return bytearray(b"VeloSpark")
                    if char.uuid == probe.MODEL_NUMBER:
                        return bytearray(b"VeloSpark Bridge CPS")
                    return bytearray(struct.pack("<I", 0x0000000C))

                async def _start_notify(
                    _char: _FakeChar, cb: Callable[[Any, bytearray], None]
                ) -> None:
                    if should_emit:
                        for i in range(5):
                            cb(
                                meas_char,
                                bytearray(
                                    _encode_cps(
                                        195,
                                        100 + i * 3,
                                        (i + 1) * 2048,
                                        50 + i,
                                        (i + 1) * 1024,
                                    )
                                ),
                            )

                c.connect.side_effect = _connect
                c.disconnect.side_effect = _disconnect
                c.read_gatt_char.side_effect = _read
                c.start_notify.side_effect = _start_notify
                return c

            out = io.StringIO()
            with (
                patch.object(
                    probe,
                    "discover_targets",
                    AsyncMock(return_value=probe.ScanResult(cps_bridge=bridge_dev)),
                ),
                patch.object(probe, "BleakClient", side_effect=_make_client),
                patch.object(probe, "PACKET_TIMEOUT_SECONDS", 0.05),
                patch.object(probe, "STREAM_DEADLINE_SECONDS", 0.05),
                contextlib.redirect_stdout(out),
            ):
                rc = await probe.run_probe()
            self.assertEqual(rc, expected_rc)
            self.assertIn(expected_msg, out.getvalue())

    async def test_duration_mode_streams_until_deadline_and_passes_verdict(self) -> None:
        bridge_dev = _bluez_device("24:0A:C4:00:00:01", "VeloSparkP", "public")
        meas_char = _FakeChar(probe.CPS_MEAS, 10, ["read", "notify"])
        bridge_services = [
            _FakeService(
                probe.CPS_SVC,
                [
                    meas_char,
                    _FakeChar(probe.SENSOR_LOC, 12, ["read"]),
                    _FakeChar(probe.CPS_FEAT, 14, ["read"]),
                ],
            ),
            _FakeService(probe.BATTERY_SVC, [_FakeChar(probe.BATTERY_LEVEL, 20, ["read"])]),
            _FakeService(
                probe.DEVICE_INFO_SVC,
                [
                    _FakeChar(probe.MANUFACTURER_NAME, 30, ["read"]),
                    _FakeChar(probe.MODEL_NUMBER, 32, ["read"]),
                ],
            ),
        ]

        c = AsyncMock()
        c.is_connected = False
        c.services = bridge_services

        async def _connect() -> bool:
            c.is_connected = True
            return True

        async def _disconnect() -> bool:
            c.is_connected = False
            return True

        async def _read(char: _FakeChar) -> bytearray:
            if char.uuid == probe.SENSOR_LOC:
                return bytearray([0x05])
            if char.uuid == probe.BATTERY_LEVEL:
                return bytearray([100])
            if char.uuid == probe.MANUFACTURER_NAME:
                return bytearray(b"VeloSpark")
            if char.uuid == probe.MODEL_NUMBER:
                return bytearray(b"VeloSpark Bridge CPS")
            return bytearray(struct.pack("<I", 0x0000000C))

        async def _start_notify(_char: _FakeChar, cb: Callable[[Any, bytearray], None]) -> None:
            for i in range(7):
                cb(
                    meas_char,
                    bytearray(
                        _encode_cps(195, 100 + i * 3, (i + 1) * 2048, 50 + i, (i + 1) * 1024)
                    ),
                )

        c.connect.side_effect = _connect
        c.disconnect.side_effect = _disconnect
        c.read_gatt_char.side_effect = _read
        c.start_notify.side_effect = _start_notify

        out = io.StringIO()
        with (
            patch.object(
                probe,
                "discover_targets",
                AsyncMock(return_value=probe.ScanResult(cps_bridge=bridge_dev)),
            ),
            patch.object(probe, "BleakClient", return_value=c),
            patch.object(probe, "PACKET_TIMEOUT_SECONDS", 2.0),
            contextlib.redirect_stdout(out),
        ):
            rc = await probe.run_probe(duration=1, target_mode="cps")

        output = out.getvalue()
        self.assertEqual(rc, 0)
        self.assertIn("monitoring for 1s", output)
        self.assertIn("[  7]", output)
        self.assertIn(
            "VERDICT: PASS — VeloSparkP healthy end-to-end (7 packets received over 1s)", output
        )

    async def test_duration_mode_fails_on_mid_stream_stall_and_disconnect(self) -> None:
        bridge_dev = _bluez_device("24:0A:C4:00:00:01", "VeloSparkP", "public")
        meas_char = _FakeChar(probe.CPS_MEAS, 10, ["read", "notify"])
        bridge_services = [
            _FakeService(
                probe.CPS_SVC,
                [
                    meas_char,
                    _FakeChar(probe.SENSOR_LOC, 12, ["read"]),
                    _FakeChar(probe.CPS_FEAT, 14, ["read"]),
                ],
            ),
            _FakeService(probe.BATTERY_SVC, [_FakeChar(probe.BATTERY_LEVEL, 20, ["read"])]),
            _FakeService(
                probe.DEVICE_INFO_SVC,
                [
                    _FakeChar(probe.MANUFACTURER_NAME, 30, ["read"]),
                    _FakeChar(probe.MODEL_NUMBER, 32, ["read"]),
                ],
            ),
        ]

        for trigger_disconnect in (False, True):

            def _make_client(
                _target: Any,
                disconnected_callback: Callable[[Any], None] | None = None,
                should_disconnect: bool = trigger_disconnect,
                **_kwargs: Any,
            ) -> AsyncMock:
                c = AsyncMock()
                c.is_connected = False
                c.services = bridge_services

                async def _connect() -> bool:
                    c.is_connected = True
                    return True

                async def _disconnect() -> bool:
                    c.is_connected = False
                    if disconnected_callback is not None:
                        disconnected_callback(c)
                    return True

                async def _read(char: _FakeChar) -> bytearray:
                    if char.uuid == probe.SENSOR_LOC:
                        return bytearray([0x05])
                    if char.uuid == probe.BATTERY_LEVEL:
                        return bytearray([100])
                    if char.uuid == probe.MANUFACTURER_NAME:
                        return bytearray(b"VeloSpark")
                    if char.uuid == probe.MODEL_NUMBER:
                        return bytearray(b"VeloSpark Bridge CPS")
                    return bytearray(struct.pack("<I", 0x0000000C))

                async def _start_notify(
                    _char: _FakeChar, cb: Callable[[Any, bytearray], None]
                ) -> None:
                    cb(meas_char, bytearray(_encode_cps(195, 100, 2048, 50, 1024)))
                    if should_disconnect and disconnected_callback is not None:
                        c.is_connected = False
                        disconnected_callback(c)

                c.connect.side_effect = _connect
                c.disconnect.side_effect = _disconnect
                c.read_gatt_char.side_effect = _read
                c.start_notify.side_effect = _start_notify
                return c

            out = io.StringIO()
            with (
                patch.object(
                    probe,
                    "discover_targets",
                    AsyncMock(return_value=probe.ScanResult(cps_bridge=bridge_dev)),
                ),
                patch.object(probe, "BleakClient", side_effect=_make_client),
                patch.object(probe, "PACKET_TIMEOUT_SECONDS", 0.05),
                contextlib.redirect_stdout(out),
            ):
                rc = await probe.run_probe(duration=2, target_mode="cps")

            output = out.getvalue()
            self.assertEqual(rc, 1)
            self.assertIn("VERDICT: FAIL — VeloSparkP stream interrupted early", output)
            if not trigger_disconnect:
                self.assertIn("Disconnected cleanly from VeloSparkP", output)

    async def test_validate_csc_gatt_and_profile_isolation(self) -> None:
        csc_meas = _FakeChar(probe.CSC_MEAS, 10, ["read", "notify"])
        csc_feat = _FakeChar(probe.CSC_FEAT, 12, ["read"])
        sensor_loc = _FakeChar(probe.SENSOR_LOC, 14, ["read"])
        sc_ctrl = _FakeChar(probe.SC_CTRL, 16, ["write", "indicate"])
        csc_services = [
            _FakeService(probe.CSC_SVC, [csc_meas, csc_feat, sensor_loc, sc_ctrl]),
            _FakeService(probe.BATTERY_SVC, [_FakeChar(probe.BATTERY_LEVEL, 20, ["read"])]),
            _FakeService(
                probe.DEVICE_INFO_SVC,
                [
                    _FakeChar(probe.MANUFACTURER_NAME, 30, ["read"]),
                    _FakeChar(probe.MODEL_NUMBER, 32, ["read"]),
                ],
            ),
        ]

        c = AsyncMock()
        c.services = csc_services
        sc_cb: Callable[[Any, bytearray], None] | None = None

        async def _read(char: _FakeChar) -> bytearray:
            if char.uuid == probe.CSC_FEAT:
                return bytearray(struct.pack("<H", 0x0003))
            if char.uuid == probe.SENSOR_LOC:
                return bytearray([0x05])
            if char.uuid == probe.BATTERY_LEVEL:
                return bytearray([100])
            if char.uuid == probe.MANUFACTURER_NAME:
                return bytearray(b"VeloSpark")
            return bytearray(b"VeloSpark Bridge CSC")

        async def _start_notify(char: _FakeChar, cb: Callable[[Any, bytearray], None]) -> None:
            nonlocal sc_cb
            if char.uuid == probe.SC_CTRL:
                sc_cb = cb

        async def _write(char: _FakeChar, data: bytes, response: bool = False) -> None:
            self.assertTrue(response)
            if char.uuid == probe.SC_CTRL and sc_cb is not None:
                sc_cb(char, bytearray([0x10, data[0], 0x02]))

        c.read_gatt_char.side_effect = _read
        c.start_notify.side_effect = _start_notify
        c.write_gatt_char.side_effect = _write

        with contextlib.redirect_stdout(io.StringIO()):
            self.assertTrue(await probe._validate_gatt(c, is_bridge=True, profile="csc"))

        # 0x1818 must NOT be present on VeloSparkS (CSC)
        c.services = [*csc_services, _FakeService(probe.CPS_SVC, [])]
        out_leak = io.StringIO()
        with contextlib.redirect_stdout(out_leak):
            self.assertFalse(await probe._validate_gatt(c, is_bridge=True, profile="csc"))
        self.assertIn("must NOT be present on VeloSparkS", out_leak.getvalue())

    async def test_run_probe_auto_dual_bridge_and_single_bridge_console_fallback(self) -> None:
        cps_dev = _bluez_device("24:0A:C4:00:00:01", "VeloSparkP", "public")
        csc_dev = _bluez_device("24:0A:C4:00:00:02", "VeloSparkS", "public")
        console_dev = _bluez_device("5A:00:00:00:00:01", "VeloSpark", "random")

        cps_meas = _FakeChar(probe.CPS_MEAS, 10, ["read", "notify"])
        csc_meas = _FakeChar(probe.CSC_MEAS, 11, ["read", "notify"])
        sc_ctrl = _FakeChar(probe.SC_CTRL, 16, ["write", "indicate"])

        def _make_client(target: Any, **_kwargs: Any) -> AsyncMock:
            c = AsyncMock()
            c.is_connected = False
            sc_cb: Callable[[Any, bytearray], None] | None = None
            is_csc = target is csc_dev
            is_cps = target is cps_dev

            if is_csc:
                c.services = [
                    _FakeService(
                        probe.CSC_SVC,
                        [
                            csc_meas,
                            _FakeChar(probe.CSC_FEAT, 12, ["read"]),
                            _FakeChar(probe.SENSOR_LOC, 14, ["read"]),
                            sc_ctrl,
                        ],
                    ),
                    _FakeService(probe.BATTERY_SVC, [_FakeChar(probe.BATTERY_LEVEL, 20, ["read"])]),
                    _FakeService(
                        probe.DEVICE_INFO_SVC,
                        [
                            _FakeChar(probe.MANUFACTURER_NAME, 30, ["read"]),
                            _FakeChar(probe.MODEL_NUMBER, 32, ["read"]),
                        ],
                    ),
                ]
            else:
                svcs = [
                    _FakeService(
                        probe.CPS_SVC,
                        [
                            cps_meas,
                            _FakeChar(probe.SENSOR_LOC, 14, ["read"]),
                            _FakeChar(probe.CPS_FEAT, 15, ["read"]),
                        ],
                    ),
                ]
                if is_cps:
                    svcs.extend(
                        [
                            _FakeService(
                                probe.BATTERY_SVC, [_FakeChar(probe.BATTERY_LEVEL, 20, ["read"])]
                            ),
                            _FakeService(
                                probe.DEVICE_INFO_SVC,
                                [
                                    _FakeChar(probe.MANUFACTURER_NAME, 30, ["read"]),
                                    _FakeChar(probe.MODEL_NUMBER, 32, ["read"]),
                                ],
                            ),
                        ]
                    )
                c.services = svcs

            async def _connect() -> bool:
                c.is_connected = True
                return True

            async def _disconnect() -> bool:
                c.is_connected = False
                return True

            async def _read(char: _FakeChar) -> bytearray:
                if char.uuid == probe.CSC_FEAT:
                    return bytearray(struct.pack("<H", 0x0003))
                if char.uuid == probe.CPS_FEAT:
                    return bytearray(struct.pack("<I", 0x0000000C))
                if char.uuid == probe.SENSOR_LOC:
                    return bytearray([0x05])
                if char.uuid == probe.BATTERY_LEVEL:
                    return bytearray([100])
                if char.uuid == probe.MANUFACTURER_NAME:
                    return bytearray(b"VeloSpark")
                return bytearray(b"VeloSpark Bridge CPS")

            async def _start_notify(char: _FakeChar, cb: Callable[[Any, bytearray], None]) -> None:
                nonlocal sc_cb
                if char.uuid == probe.SC_CTRL:
                    sc_cb = cb
                    return
                for i in range(5):
                    if is_csc:
                        pkt = struct.pack(
                            "<BIHHH", 0x03, 10 + i, (i + 1) * 1024, 5 + i, (i + 1) * 1024
                        )
                        cb(csc_meas, bytearray(pkt))
                    else:
                        pkt = _encode_cps(180, 10 + i, (i + 1) * 2048, 5 + i, (i + 1) * 1024)
                        cb(cps_meas, bytearray(pkt))

            async def _write(char: _FakeChar, data: bytes, response: bool = False) -> None:
                if char.uuid == probe.SC_CTRL and sc_cb is not None:
                    sc_cb(char, bytearray([0x10, data[0], 0x02]))

            c.connect.side_effect = _connect
            c.disconnect.side_effect = _disconnect
            c.read_gatt_char.side_effect = _read
            c.start_notify.side_effect = _start_notify
            c.write_gatt_char.side_effect = _write
            return c

        # 1. Both bridges found (even if console glimpsed) -> probes CPS + CSC, skips console
        out_both = io.StringIO()
        with (
            patch.object(
                probe,
                "discover_targets",
                AsyncMock(
                    return_value=probe.ScanResult(
                        cps_bridge=cps_dev,
                        csc_bridge=csc_dev,
                        console=console_dev,
                        console_candidates=[console_dev],
                    )
                ),
            ),
            patch.object(probe, "BleakClient", side_effect=_make_client),
            contextlib.redirect_stdout(out_both),
        ):
            rc_both = await probe.run_probe()
        self.assertEqual(rc_both, 0)
        self.assertIn(
            "OVERALL VERDICT: PASS — VeloSparkP and VeloSparkS healthy.", out_both.getvalue()
        )

        # 2. Only 1 bridge + console visible -> probes CPS + console fallback
        out_one = io.StringIO()
        with (
            patch.object(
                probe,
                "discover_targets",
                AsyncMock(
                    return_value=probe.ScanResult(
                        cps_bridge=cps_dev,
                        console=console_dev,
                        console_candidates=[console_dev],
                    )
                ),
            ),
            patch.object(probe, "BleakClient", side_effect=_make_client),
            contextlib.redirect_stdout(out_one),
        ):
            rc_one = await probe.run_probe()
        self.assertEqual(rc_one, 0)
        self.assertIn("2nd console slot available (only 1 bridge detected).", out_one.getvalue())
        self.assertIn(
            "OVERALL VERDICT: PASS — VeloSparkP and VeloSpark healthy.", out_one.getvalue()
        )

    async def test_validate_sc_control_point_failure_cases(self) -> None:
        # 1. Missing 0x2A55 characteristic
        c = AsyncMock()
        c.services = [_FakeService(probe.CSC_SVC, [])]
        with contextlib.redirect_stdout(io.StringIO()):
            self.assertFalse(await probe._validate_sc_control_point(c))

        # 2. Unexpected indication response (0x10 0x01 0x01 instead of 0x10 0x01 0x02)
        sc_ctrl = _FakeChar(probe.SC_CTRL, 16, ["write", "indicate"])
        c.services = [_FakeService(probe.CSC_SVC, [sc_ctrl])]
        sc_cb: Callable[[Any, bytearray], None] | None = None

        async def _start_notify(_char: _FakeChar, cb: Callable[[Any, bytearray], None]) -> None:
            nonlocal sc_cb
            sc_cb = cb

        async def _write_bad_resp(char: _FakeChar, data: bytes, response: bool = False) -> None:
            if sc_cb is not None:
                sc_cb(char, bytearray([0x10, data[0], 0x01]))

        c.start_notify.side_effect = _start_notify
        c.write_gatt_char.side_effect = _write_bad_resp
        with contextlib.redirect_stdout(io.StringIO()):
            self.assertFalse(await probe._validate_sc_control_point(c))

        # 3. Indication timeout
        c.write_gatt_char.side_effect = AsyncMock()
        with (
            patch.object(probe, "GATT_READ_TIMEOUT_SECONDS", 0.02),
            contextlib.redirect_stdout(io.StringIO()),
        ):
            self.assertFalse(await probe._validate_sc_control_point(c))
        c.stop_notify.assert_awaited()

    async def test_discover_targets_explicit_modes(self) -> None:
        cps_dev = _bluez_device("24:0A:C4:00:00:01", "VeloSparkP", "public")
        csc_dev = _bluez_device("24:0A:C4:00:00:02", "VeloSparkS", "public")
        console_dev = _bluez_device("5A:00:00:00:00:01", "VeloSpark", "random")

        _FakeScanner.scripted_events = [
            (0.0, cps_dev, _make_adv("VeloSparkP", [probe.CPS_SVC])),
            (0.01, csc_dev, _make_adv("VeloSparkS", [probe.CSC_SVC])),
            (0.02, console_dev, _make_adv("VeloSpark", [probe.CPS_SVC])),
        ]

        with (
            patch.object(probe, "BleakScanner", _FakeScanner),
            patch("velospark_probe.asyncio.sleep", AsyncMock()),
            contextlib.redirect_stdout(io.StringIO()),
        ):
            res_cps = await probe.discover_targets(scan_timeout=1.0, target_mode="cps")
            res_csc = await probe.discover_targets(scan_timeout=1.0, target_mode="csc")
            res_console = await probe.discover_targets(scan_timeout=1.0, target_mode="console")

        self.assertIs(res_cps.cps_bridge, cps_dev)
        self.assertIs(res_csc.csc_bridge, csc_dev)
        self.assertIs(res_console.console, console_dev)

    async def test_csc_live_packet_failure_verdicts(self) -> None:
        csc_dev = _bluez_device("24:0A:C4:00:00:02", "VeloSparkS", "public")
        csc_meas = _FakeChar(probe.CSC_MEAS, 11, ["read", "notify"])
        sc_ctrl = _FakeChar(probe.SC_CTRL, 16, ["write", "indicate"])
        csc_services = [
            _FakeService(
                probe.CSC_SVC,
                [
                    csc_meas,
                    _FakeChar(probe.CSC_FEAT, 12, ["read"]),
                    _FakeChar(probe.SENSOR_LOC, 14, ["read"]),
                    sc_ctrl,
                ],
            ),
            _FakeService(probe.BATTERY_SVC, [_FakeChar(probe.BATTERY_LEVEL, 20, ["read"])]),
            _FakeService(
                probe.DEVICE_INFO_SVC,
                [
                    _FakeChar(probe.MANUFACTURER_NAME, 30, ["read"]),
                    _FakeChar(probe.MODEL_NUMBER, 32, ["read"]),
                ],
            ),
        ]

        for emit_bad_flags, expected_msg in [
            (True, "Flags != 0x03."),
            (False, "no live 0x2A5B packets arrived from upstream"),
        ]:

            def _make_csc_client(
                _target: Any, bad_flags: bool = emit_bad_flags, **_kwargs: Any
            ) -> AsyncMock:
                c = AsyncMock()
                c.is_connected = False
                c.services = csc_services
                sc_cb: Callable[[Any, bytearray], None] | None = None

                async def _connect() -> bool:
                    c.is_connected = True
                    return True

                async def _disconnect() -> bool:
                    c.is_connected = False
                    return True

                async def _read(char: _FakeChar) -> bytearray:
                    if char.uuid == probe.CSC_FEAT:
                        return bytearray(struct.pack("<H", 0x0003))
                    if char.uuid == probe.SENSOR_LOC:
                        return bytearray([0x05])
                    if char.uuid == probe.BATTERY_LEVEL:
                        return bytearray([100])
                    if char.uuid == probe.MANUFACTURER_NAME:
                        return bytearray(b"VeloSpark")
                    return bytearray(b"VeloSpark Bridge CSC")

                async def _start_notify(
                    char: _FakeChar, cb: Callable[[Any, bytearray], None]
                ) -> None:
                    nonlocal sc_cb
                    if char.uuid == probe.SC_CTRL:
                        sc_cb = cb
                        return
                    if bad_flags:
                        for i in range(5):
                            pkt = struct.pack("<BIH", 0x01, 10 + i, (i + 1) * 1024)
                            cb(csc_meas, bytearray(pkt))

                async def _write(char: _FakeChar, data: bytes, response: bool = False) -> None:
                    if char.uuid == probe.SC_CTRL and sc_cb is not None:
                        sc_cb(char, bytearray([0x10, data[0], 0x02]))

                c.connect.side_effect = _connect
                c.disconnect.side_effect = _disconnect
                c.read_gatt_char.side_effect = _read
                c.start_notify.side_effect = _start_notify
                c.write_gatt_char.side_effect = _write
                return c

            out = io.StringIO()
            with (
                patch.object(
                    probe,
                    "discover_targets",
                    AsyncMock(return_value=probe.ScanResult(csc_bridge=csc_dev)),
                ),
                patch.object(probe, "BleakClient", side_effect=_make_csc_client),
                patch.object(probe, "PACKET_TIMEOUT_SECONDS", 0.05),
                patch.object(probe, "STREAM_DEADLINE_SECONDS", 0.05),
                contextlib.redirect_stdout(out),
            ):
                rc = await probe.run_probe(target_mode="csc")
            self.assertEqual(rc, 1)
            self.assertIn(expected_msg, out.getvalue())


if __name__ == "__main__":
    unittest.main()
