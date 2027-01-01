"""Test backend Casa/widget fuori da HA: aggregazione, delega, errori."""

import asyncio
import importlib.util
import sys
import types

pkg = types.ModuleType("habix_confirm")
pkg.__path__ = ["custom_components/habix_confirm"]
sys.modules.setdefault("habix_confirm", pkg)
spec = importlib.util.spec_from_file_location(
    "habix_confirm.phone_home",
    "custom_components/habix_confirm/phone_home.py")
ph = importlib.util.module_from_spec(spec)
sys.modules["habix_confirm.phone_home"] = ph
spec.loader.exec_module(ph)


class State:
    def __init__(self, state, name=None, entity_id=None, **attrs):
        self.state = state
        self.entity_id = entity_id
        self.attributes = dict(attrs)
        if name:
            self.attributes["friendly_name"] = name


class States:
    def __init__(self, mapping):
        self.mapping = {}
        for entity_id, state in mapping.items():
            state.entity_id = entity_id
            self.mapping[entity_id] = state

    def get(self, entity_id):
        return self.mapping.get(entity_id)

    def async_all(self, domain):
        return [state for entity_id, state in self.mapping.items()
                if entity_id.startswith(domain + ".")]


class Hass:
    def __init__(self, data=None, states=None):
        self.data = data or {}
        self.states = States(states or {})


class WasteApi:
    def __init__(self):
        self.calls = []

    async def async_summary(self, user_id):
        self.calls.append(("summary", user_id))
        return {"today": [{"type": "umido", "label": "Umido"}],
                "bin_out": False}

    async def async_mark_out(self, user_id):
        self.calls.append(("out", user_id))
        return {"ok": True, "bin_out": True}

    async def async_mark_returned(self, user_id):
        self.calls.append(("returned", user_id))
        return {"ok": True, "bin_out": False}


class ReminderApi:
    def __init__(self):
        self.calls = []

    async def async_summary(self, user_id):
        return {"pending": [{"id": "r1", "title": "Vitamina"}],
                "pending_count": 1}

    async def async_done(self, reminder_id, user_id):
        self.calls.append(("done", reminder_id, user_id))
        if reminder_id == "altri":
            raise PermissionError("Non è un tuo promemoria")
        if reminder_id == "inesistente":
            raise LookupError(reminder_id)
        return {"ok": True}

    async def async_snooze(self, occ_id, user_id, minutes=60):
        self.calls.append(("snooze", occ_id, user_id, minutes))
        return {"ok": True, "minutes": minutes}


async def main() -> None:
    # Moduli mancanti + nessuna entità: mai rompere, tutto dichiarato.
    payload = await ph.async_home_payload(Hass(), {}, "user-luca")
    assert payload["waste"]["available"] is False
    assert payload["waste"]["configured"] is False
    assert payload["reminders"]["available"] is False
    assert payload["home"]["alarm"]["configured"] is False
    assert payload["home"]["alarm"]["label"] == "Non configurato"
    assert payload["home"]["garage"]["entity_id"] is None

    # Aggregazione completa con stati italiani e toni.
    waste, reminders = WasteApi(), ReminderApi()
    hass = Hass(
        data={"serit_rifiuti": {"phone_api": waste},
              "reminder_hub": {"phone_api": reminders}},
        states={
            "alarm_control_panel.casa": State("armed_away", "Allarme"),
            "cover.basculante": State("open", "Basculante"),
        })
    options = {"alarm_entity": "alarm_control_panel.casa",
               "garage_cover_entity": "cover.basculante",
               "altro": "ignorato"}
    payload = await ph.async_home_payload(hass, options, "user-luca")
    assert payload["waste"]["available"] is True
    assert payload["waste"]["today"][0]["label"] == "Umido"
    assert payload["reminders"]["pending_count"] == 1
    alarm = payload["home"]["alarm"]
    assert alarm["label"] == "Inserito · fuori casa"
    assert alarm["tone"] == "warn" and alarm["available"] is True
    garage = payload["home"]["garage"]
    assert garage["label"] == "Aperta" and garage["name"] == "Basculante"
    assert ("summary", "user-luca") in waste.calls

    # Entità configurata ma assente/indisponibile: onesto, non crash.
    payload = await ph.async_home_payload(
        Hass(states={"cover.x": State("unavailable")}),
        {"alarm_entity": "alarm_control_panel.manca",
         "garage_cover_entity": "cover.x"}, "u")
    assert payload["home"]["alarm"]["label"] == "Entità non trovata"
    assert payload["home"]["alarm"]["configured"] is True
    assert payload["home"]["garage"]["available"] is False
    assert payload["home"]["garage"]["label"] == "Non disponibile"

    # Opzioni ripulite: vuoti e tipi strani scartati, nessun default.
    assert ph.clean_options({"alarm_entity": "  ",
                             "garage_cover_entity": 3}) == {}
    assert ph.clean_options(None) == {}
    assert ph.clean_options(
        {"alarm_entity": " alarm_control_panel.casa "}) == {
            "alarm_entity": "alarm_control_panel.casa"}

    # Delega azioni rifiuti/promemoria con utente dal device.
    result = await ph.module_action(
        hass, ph.WASTE_DOMAIN, ph.WASTE_OUT_METHODS,
        {"user_id": "user-luca"}, "Rifiuti")
    assert result["bin_out"] is True
    result = await ph.module_action(
        hass, ph.WASTE_DOMAIN, ph.WASTE_RETURNED_METHODS,
        {"user_id": "user-luca"}, "Rifiuti")
    assert result["bin_out"] is False
    result = await ph.module_action(
        hass, ph.REMINDER_DOMAIN, ph.REMINDER_DONE_METHODS,
        ph.reminder_values("r1", "user-luca"), "Promemoria")
    assert result["ok"] is True
    result = await ph.module_action(
        hass, ph.REMINDER_DOMAIN, ph.REMINDER_SNOOZE_METHODS,
        ph.reminder_values("r1", "user-luca", 60), "Promemoria")
    assert result["minutes"] == 60
    assert ("snooze", "r1", "user-luca", 60) in reminders.calls

    # Errori onesti: 403 altrui, 404 inesistente, 503 modulo assente.
    for reminder_id, status in (("altri", 403), ("inesistente", 404)):
        try:
            await ph.module_action(
                hass, ph.REMINDER_DOMAIN, ph.REMINDER_DONE_METHODS,
                ph.reminder_values(reminder_id, "user-luca"),
                "Promemoria")
            raise AssertionError("doveva sollevare PhoneHomeError")
        except ph.PhoneHomeError as err:
            assert err.status == status, (reminder_id, err.status)
    try:
        await ph.module_action(
            Hass(), ph.WASTE_DOMAIN, ph.WASTE_OUT_METHODS,
            {"user_id": "u"}, "Rifiuti")
        raise AssertionError("doveva sollevare PhoneHomeError")
    except ph.PhoneHomeError as err:
        assert err.status == 503

    # ValueError modulo: inesistente 404, incoerente 409.
    class ValueApi:
        async def async_done(self, user_id, reminder_id):
            raise ValueError("Promemoria inesistente")

        async def async_mark_out(self, user_id):
            raise ValueError("Bidone già ritirato")

    hass2 = Hass(data={"reminder_hub": {"phone_api": ValueApi()},
                       "serit_rifiuti": {"phone_api": ValueApi()}})
    for domain, methods, values, status in (
            (ph.REMINDER_DOMAIN, ph.REMINDER_DONE_METHODS,
             ph.reminder_values("x", "u"), 404),
            (ph.WASTE_DOMAIN, ph.WASTE_OUT_METHODS,
             {"user_id": "u"}, 409)):
        try:
            await ph.module_action(hass2, domain, methods, values, "X")
            raise AssertionError("doveva sollevare PhoneHomeError")
        except ph.PhoneHomeError as err:
            assert err.status == status, err.status

    # Modulo che esplode nel riepilogo: sezione non disponibile.
    class Broken:
        async def async_summary(self, user_id):
            raise RuntimeError("boom")

    payload = await ph.async_home_payload(
        Hass(data={"serit_rifiuti": {"phone_api": Broken()}}),
        {}, "u")
    assert payload["waste"]["available"] is False
    assert payload["waste"]["configured"] is True

    # Etichette principali allarme/basculante.
    assert ph.entity_payload(
        State("disarmed"), "alarm_control_panel.x", "alarm"
    )["label"] == "Disarmato"
    assert ph.entity_payload(
        State("triggered"), "alarm_control_panel.x", "alarm"
    )["tone"] == "alert"
    assert ph.entity_payload(
        State("closed"), "cover.x", "garage")["tone"] == "ok"

    # Creazione promemoria da Condividi: validazione + delega.
    from datetime import datetime, timezone

    now = datetime(2026, 12, 23, 20, 0, tzinfo=timezone.utc)
    cleaned = ph.clean_reminder_create({
        "title": "  Chiamare   dentista ",
        "message": "https://example.com",
        "due_at": "2026-12-24T18:30:00+01:00",
    }, now=now)
    assert cleaned == {
        "title": "Chiamare dentista",
        "message": "https://example.com",
        "due_at": "2026-12-24T18:30:00+01:00",
    }
    for bad in (
        {"title": "", "due_at": "2026-12-24T18:30:00+01:00"},
        {"title": "x" * 81, "due_at": "2026-12-24T18:30:00+01:00"},
        {"title": "Ok", "message": "x" * 301,
         "due_at": "2026-12-24T18:30:00+01:00"},
        {"title": "Ok", "due_at": "domani"},
        {"title": "Ok", "due_at": "2026-12-24T18:30:00"},
        {"title": "Ok", "due_at": "2026-12-23T18:30:00+01:00"},
        "non-un-dict",
    ):
        try:
            ph.clean_reminder_create(bad, now=now)
        except ph.PhoneHomeError as err:
            assert err.status == 400, (bad, err.status)
        else:
            raise AssertionError(f" doveva fallire: {bad!r}")

    class CreateApi:
        def __init__(self):
            self.calls = []

        async def async_create(self, user_id, title, message, due_at):
            self.calls.append((user_id, title, message, due_at))
            return {"ok": True, "reminder_id": "r1"}

    create_api = CreateApi()
    result = await ph.module_action(
        Hass(data={"reminder_hub": {"phone_api": create_api}}),
        ph.REMINDER_DOMAIN, ph.REMINDER_CREATE_METHODS,
        ph.reminder_create_values(cleaned, "u1"),
        "Promemoria", value_error_status=400)
    assert result["reminder_id"] == "r1"
    assert create_api.calls == [(
        "u1", "Chiamare dentista", "https://example.com",
        "2026-12-24T18:30:00+01:00")]

    # Reminder Hub vecchio senza async_create: 503 onesto.
    class OldReminderApi:
        async def async_summary(self, user_id):
            return {"available": True}

    try:
        await ph.module_action(
            Hass(data={"reminder_hub": {
                "phone_api": OldReminderApi()}}),
            ph.REMINDER_DOMAIN, ph.REMINDER_CREATE_METHODS,
            ph.reminder_create_values(cleaned, "u1"),
            "Promemoria", value_error_status=400)
    except ph.PhoneHomeError as err:
        assert err.status == 503, err.status
    else:
        raise AssertionError("async_create assente doveva dare 503")

    # --- Android Auto: sorgenti nuove, solo se esistono/configurate.
    payload = await ph.async_home_payload(Hass(), {}, "u")
    car = payload["car"]
    for key in ("alarm", "garage", "gate", "power", "lights",
                "temperatures", "waste"):
        assert car[key]["available"] is False, key
        assert car[key]["configured"] is False, key
    assert car["temperatures"]["items"] == []
    assert car["lights"]["on_count"] == 0

    hass_car = Hass(
        data={"serit_rifiuti": {"phone_api": WasteApi()}},
        states={
            "alarm_control_panel.casa": State("disarmed", "Allarme"),
            "cover.basculante": State("closed", "Basculante"),
            "lock.cancelletto": State("locked", "Cancelletto"),
            "sensor.consumo": State(
                "850", "Consumo casa", unit_of_measurement="W",
                device_class="power"),
            "light.cucina": State("on", "Cucina"),
            "light.sala": State("on", "Sala"),
            "light.bagno": State("off", "Bagno"),
            "light.guasto": State("unavailable", "Guasto"),
            "climate.sala": State(
                "heat", "Sala", current_temperature=21.26),
            "sensor.camera": State(
                "19.5", "Camera", unit_of_measurement="°C"),
            "sensor.fahrenheit": State(
                "68", "Studio", unit_of_measurement="°F"),
        })
    options = {
        "alarm_entity": "alarm_control_panel.casa",
        "garage_cover_entity": "cover.basculante",
        "gate_lock_entity": "lock.cancelletto",
        "power_entity": "sensor.consumo",
        "temperature_entities": [
            "climate.sala", "sensor.camera", "sensor.fahrenheit",
            "climate.sala", "light.cucina", ""],
    }
    payload = await ph.async_home_payload(hass_car, options, "u")
    car = payload["car"]
    assert car["gate"]["label"] == "Chiuso"
    assert car["gate"]["available"] is True
    assert car["power"]["value_w"] == 850
    assert car["power"]["label"] == "850 W"
    assert car["lights"]["on_count"] == 2
    assert car["lights"]["total_count"] == 4
    assert car["lights"]["on_names"] == ["Cucina", "Sala"]
    assert car["lights"]["label"] == "2 accese"
    temps = car["temperatures"]
    assert temps["available"] is True and temps["configured"] is True
    assert [item["label"] for item in temps["items"]] == [
        "21,3 °C", "19,5 °C", "20,0 °C"]
    assert car["waste"]["available"] is True
    # home e car condividono le stesse sezioni Casa.
    assert payload["home"]["power"] == car["power"]
    assert payload["home"]["lights"] == car["lights"]

    # kW normalizzati, unità non potenza e valori sporchi: onesti.
    assert ph.power_payload(
        State("1.25", unit_of_measurement="kW"),
        "sensor.x")["label"] == "1,25 kW"
    bad_power = ph.power_payload(
        State("12", unit_of_measurement="kWh"), "sensor.x")
    assert bad_power["available"] is False
    assert bad_power["configured"] is True
    assert ph.power_payload(
        State("unavailable", unit_of_measurement="W"),
        "sensor.x")["available"] is False

    # Luci tutte spente = sezione disponibile con conteggio zero;
    # tutte indisponibili = configurata ma non disponibile.
    off = ph.lights_payload(States({"light.a": State("off", "A")}))
    assert off["available"] is True and off["label"] == "Tutte spente"
    broken = ph.lights_payload(
        States({"light.a": State("unavailable", "A")}))
    assert broken["configured"] is True
    assert broken["available"] is False

    # Temperature configurate ma assenti: niente valori inventati.
    temps = ph.temperatures_payload(
        States({}), ["climate.manca", "sensor.manca"])
    assert temps["configured"] is True
    assert temps["available"] is False
    assert all(item["value_c"] is None for item in temps["items"])

    # clean_options: domini sbagliati scartati, lista ripulita.
    assert ph.clean_options({
        "power_entity": "light.cucina",
        "gate_lock_entity": " lock.cancelletto ",
        "temperature_entities": "climate.sala",
    }) == {
        "gate_lock_entity": "lock.cancelletto",
        "temperature_entities": ["climate.sala"],
    }
    assert ph.entity_payload(
        State("jammed"), "lock.x", "gate")["tone"] == "alert"

    print("test_phone_home: OK")


if __name__ == "__main__":
    asyncio.run(main())
