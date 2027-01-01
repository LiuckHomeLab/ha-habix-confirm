"""Backend «Casa» per i widget telefono di Habix Home.

Aggregazione in sola lettura + delega azioni ai moduli Habix che
espongono ``phone_api`` in ``hass.data``:

- Waste Collection Calendar: ``hass.data["serit_rifiuti"]["phone_api"]``
- Reminder Hub: ``hass.data["reminder_hub"]["phone_api"]``

Contratto atteso dai moduli (tollerante sulle firme, mai rotture):

- ``async_summary(user_id)`` -> dict JSON-serializzabile del riepilogo
  dell'utente (rifiuti di oggi/domani, promemoria propri, ...).
- Rifiuti: ``async_mark_out(user_id)`` / ``async_mark_returned(user_id)``
  (alias accettati sotto), idempotenti lato modulo.
- Promemoria: ``async_done(reminder_id, user_id)`` /
  ``async_snooze(reminder_id, user_id, minutes)`` (alias accettati),
  idempotenti lato modulo; il modulo verifica che il promemoria sia
  dell'utente e solleva ``PermissionError``/``LookupError`` se no.
- Creazione promemoria da Condividi (app 0.4.2+):
  ``async_create(user_id, title, message, due_at)`` con ``due_at``
  ISO 8601 con fuso; il modulo crea un promemoria personale una
  tantum per quell'utente (destinatario: il suo telefono) e ritorna
  un dict. Metodo assente (Reminder Hub vecchio) => 503 onesto,
  mai una creazione simulata.

Modulo assente o non configurato => sezione ``available: False``,
mai un'eccezione che rompe l'aggregazione. Le azioni su modulo
assente danno errore onesto 503; permessi 403; non trovato 404.

Allarme e basculante arrivano dalle opzioni generiche
``alarm_entity`` / ``garage_cover_entity`` (nessun default personale):
senza configurazione la sezione dichiara ``configured: False``.

Android Auto (app 0.5.13+): lo stesso payload espone ``car`` con
allarme, luci accese (conteggio automatico ``light.*``, solo se
esistono luci), consumo (``power_entity``, sensore W), basculante,
cancelletto (``gate_lock_entity``, lock), temperature
(``temperature_entities``, lista climate/sensor opzionale) e
rifiuti. Ogni sezione dichiara ``available``/``configured``: l'app
mostra solo le sezioni ``available``, mai segnaposto per sorgenti
assenti o non configurate.

Questo modulo non importa Home Assistant: testabile fuori da HA con
oggetti finti (``hass.data`` dict, ``hass.states.get``).
"""

from __future__ import annotations

import inspect
import logging
from datetime import datetime, timedelta, timezone
from typing import Any

_LOGGER = logging.getLogger(__name__)

WASTE_DOMAIN = "serit_rifiuti"
REMINDER_DOMAIN = "reminder_hub"

OPT_ALARM_ENTITY = "alarm_entity"
OPT_GARAGE_COVER_ENTITY = "garage_cover_entity"
OPT_POWER_ENTITY = "power_entity"
OPT_GATE_LOCK_ENTITY = "gate_lock_entity"
OPT_TEMPERATURE_ENTITIES = "temperature_entities"

# Domini accettati per le opzioni Casa/Auto (candidati coerenti in
# config flow, websocket e pannello).
HOME_OPTION_DOMAINS = {
    OPT_ALARM_ENTITY: ("alarm_control_panel",),
    OPT_GARAGE_COVER_ENTITY: ("cover",),
    OPT_POWER_ENTITY: ("sensor",),
    OPT_GATE_LOCK_ENTITY: ("lock",),
    OPT_TEMPERATURE_ENTITIES: ("climate", "sensor"),
}

# Nomi metodo accettati per la delega azioni (primo presente vince).
WASTE_OUT_METHODS = (
    "async_mark_out", "async_out", "async_set_out",
    "async_mark_bin_out", "async_confirm_out", "async_bin_out",
)
WASTE_RETURNED_METHODS = (
    "async_mark_returned", "async_returned", "async_set_returned",
    "async_mark_bin_returned", "async_confirm_returned",
    "async_bin_returned", "async_mark_in",
)
REMINDER_DONE_METHODS = (
    "async_done", "async_complete", "async_mark_done",
    "async_finish",
)
REMINDER_SNOOZE_METHODS = (
    "async_snooze", "async_postpone", "async_remind_later",
)
REMINDER_CREATE_METHODS = (
    "async_create", "async_create_reminder", "async_add_reminder",
)

_ALARM_LABELS = {
    "disarmed": ("Disarmato", "ok"),
    "armed_home": ("Inserito · in casa", "warn"),
    "armed_away": ("Inserito · fuori casa", "warn"),
    "armed_night": ("Inserito · notte", "warn"),
    "armed_vacation": ("Inserito · vacanza", "warn"),
    "armed_custom_bypass": ("Inserito · personalizzato", "warn"),
    "arming": ("Inserimento in corso…", "warn"),
    "disarming": ("Disinserimento in corso…", "neutral"),
    "pending": ("In attesa…", "warn"),
    "triggered": ("Allarme in corso", "alert"),
    "unavailable": ("Non disponibile", "neutral"),
    "unknown": ("Stato sconosciuto", "neutral"),
}

_GARAGE_LABELS = {
    "closed": ("Chiusa", "ok"),
    "open": ("Aperta", "warn"),
    "opening": ("Apertura in corso…", "warn"),
    "closing": ("Chiusura in corso…", "neutral"),
    "stopped": ("Ferma", "warn"),
    "unavailable": ("Non disponibile", "neutral"),
    "unknown": ("Stato sconosciuto", "neutral"),
}

_GATE_LABELS = {
    "locked": ("Chiuso", "ok"),
    "unlocked": ("Aperto", "warn"),
    "locking": ("Chiusura in corso…", "neutral"),
    "unlocking": ("Apertura in corso…", "warn"),
    "open": ("Aperto", "warn"),
    "opening": ("Apertura in corso…", "warn"),
    "closing": ("Chiusura in corso…", "neutral"),
    "jammed": ("Bloccato", "alert"),
    "unavailable": ("Non disponibile", "neutral"),
    "unknown": ("Stato sconosciuto", "neutral"),
}

_ENTITY_KINDS = {
    "alarm": ("Allarme", _ALARM_LABELS),
    "garage": ("Basculante", _GARAGE_LABELS),
    "gate": ("Cancelletto", _GATE_LABELS),
}


class PhoneHomeError(Exception):
    """Errore onesto verso il telefono, con status HTTP."""

    def __init__(self, status: int, message: str) -> None:
        super().__init__(message)
        self.status = status
        self.message = message


def clean_options(raw: Any) -> dict[str, Any]:
    """Opzioni Casa/Auto ripulite: solo entità valide, no default.

    ``temperature_entities`` è una lista (climate/sensor): stringhe
    vuote, duplicati e domini diversi vengono scartati; una singola
    stringa viene accettata come lista di uno (tolleranza verso
    opzioni salvate a mano). Le singole entità devono stare nel
    dominio atteso, altrimenti sono scartate invece di produrre
    sezioni finte.
    """
    out: dict[str, Any] = {}
    if not isinstance(raw, dict):
        return out
    for key, domains in HOME_OPTION_DOMAINS.items():
        if key == OPT_TEMPERATURE_ENTITIES:
            continue
        value = raw.get(key)
        if isinstance(value, str) and value.strip():
            entity_id = value.strip()
            if entity_id.split(".", 1)[0] in domains:
                out[key] = entity_id
    raw_temps = raw.get(OPT_TEMPERATURE_ENTITIES)
    if isinstance(raw_temps, str):
        raw_temps = [raw_temps]
    if isinstance(raw_temps, (list, tuple)):
        temps: list[str] = []
        for value in raw_temps:
            if not isinstance(value, str):
                continue
            entity_id = value.strip()
            if not entity_id or entity_id in temps:
                continue
            if entity_id.split(".", 1)[0] in \
                    HOME_OPTION_DOMAINS[OPT_TEMPERATURE_ENTITIES]:
                temps.append(entity_id)
        if temps:
            out[OPT_TEMPERATURE_ENTITIES] = temps
    return out


def entity_payload(state: Any, entity_id: str | None,
                   kind: str) -> dict[str, Any]:
    """Sezione allarme/basculante/cancelletto, etichetta e tono."""
    default_name, labels = _ENTITY_KINDS.get(
        kind, ("Casa", _GARAGE_LABELS))
    if not entity_id:
        return {
            "available": False,
            "configured": False,
            "entity_id": None,
            "name": default_name,
            "state": None,
            "label": "Non configurato",
            "tone": "neutral",
        }
    if state is None:
        return {
            "available": False,
            "configured": True,
            "entity_id": entity_id,
            "name": default_name,
            "state": None,
            "label": "Entità non trovata",
            "tone": "neutral",
        }
    raw_state = getattr(state, "state", None)
    state_text = str(raw_state) if raw_state is not None else "unknown"
    attrs = getattr(state, "attributes", None) or {}
    name = attrs.get("friendly_name") or default_name
    label, tone = labels.get(
        state_text, (state_text.replace("_", " ").capitalize(),
                     "neutral"))
    return {
        "available": state_text not in ("unavailable", "unknown"),
        "configured": True,
        "entity_id": entity_id,
        "name": str(name),
        "state": state_text,
        "label": label,
        "tone": tone,
    }


def _number(value: Any) -> float | None:
    try:
        number = float(value)
    except (TypeError, ValueError):
        return None
    if number != number or number in (float("inf"), float("-inf")):
        return None
    return number


def _italian_number(value: float, decimals: int = 0) -> str:
    text = f"{value:,.{decimals}f}"
    return text.replace(",", " ").replace(".", ",")


def power_payload(state: Any,
                  entity_id: str | None) -> dict[str, Any]:
    """Consumo istantaneo da sensore potenza, normalizzato in W."""
    base = {
        "available": False,
        "configured": bool(entity_id),
        "entity_id": entity_id,
        "name": "Consumo",
        "state": None,
        "value_w": None,
        "label": "Non configurato" if not entity_id
        else "Entità non trovata",
        "tone": "neutral",
    }
    if not entity_id or state is None:
        return base
    attrs = getattr(state, "attributes", None) or {}
    base["name"] = str(attrs.get("friendly_name") or "Consumo")
    raw_state = getattr(state, "state", None)
    base["state"] = str(raw_state) if raw_state is not None else None
    value = _number(raw_state)
    if value is None:
        base["label"] = "Non disponibile"
        return base
    unit = str(attrs.get("unit_of_measurement") or "W").strip()
    factor = {"w": 1.0, "kw": 1000.0, "mw": 0.001}.get(
        unit.lower())
    if factor is None:
        # Unità diversa da potenza: niente conversione inventata.
        base["label"] = "Non disponibile"
        return base
    watts = value * factor
    base.update({
        "available": True,
        "value_w": round(watts, 1),
        "label": (f"{_italian_number(watts)} W" if abs(watts) < 1000
                  else f"{_italian_number(watts / 1000, 2)} kW"),
        "tone": "neutral",
    })
    return base


def _all_states(states: Any, domain: str) -> list[Any]:
    """Stati di un dominio: async_all HA, fallback tollerante."""
    if states is None:
        return []
    async_all = getattr(states, "async_all", None)
    if callable(async_all):
        try:
            return list(async_all(domain) or [])
        except Exception:  # noqa: BLE001
            return []
    all_states = getattr(states, "all", None)
    if callable(all_states):
        try:
            return [
                state for state in (all_states() or [])
                if str(getattr(state, "entity_id", ""))
                .startswith(domain + ".")]
        except Exception:  # noqa: BLE001
            return []
    return []


def lights_payload(states: Any) -> dict[str, Any]:
    """Luci accese: conteggio automatico light.*, nessuna opzione.

    Nessuna luce in Home Assistant => ``configured``/``available``
    False e l'app non mostra la riga. Luci presenti ma tutte
    indisponibili: configurate, non disponibili.
    """
    lights = _all_states(states, "light")
    on_names: list[str] = []
    known = 0
    for state in lights:
        state_text = str(getattr(state, "state", "") or "")
        if state_text in ("unavailable", "unknown", ""):
            continue
        known += 1
        if state_text == "on":
            attrs = getattr(state, "attributes", None) or {}
            name = attrs.get("friendly_name") or getattr(
                state, "entity_id", None)
            if name:
                on_names.append(str(name))
    on_names.sort(key=str.lower)
    total = len(lights)
    if total == 0:
        label = "Nessuna luce"
    elif known == 0:
        label = "Non disponibile"
    elif not on_names:
        label = "Tutte spente"
    elif len(on_names) == 1:
        label = "1 accesa"
    else:
        label = f"{len(on_names)} accese"
    return {
        "available": known > 0,
        "configured": total > 0,
        "entity_id": None,
        "name": "Luci",
        "state": "on" if on_names else "off" if known else None,
        "on_count": len(on_names),
        "total_count": total,
        "on_names": on_names[:8],
        "label": label,
        "tone": "warn" if on_names else "ok" if known else "neutral",
    }


def _temperature_item(state: Any, entity_id: str) -> dict[str, Any]:
    item: dict[str, Any] = {
        "available": False,
        "configured": True,
        "entity_id": entity_id,
        "name": entity_id,
        "state": None,
        "value_c": None,
        "label": "Non disponibile",
        "tone": "neutral",
    }
    if state is None:
        item["label"] = "Entità non trovata"
        return item
    attrs = getattr(state, "attributes", None) or {}
    item["name"] = str(attrs.get("friendly_name") or entity_id)
    raw_state = getattr(state, "state", None)
    item["state"] = str(raw_state) if raw_state is not None else None
    if entity_id.startswith("climate."):
        value = _number(attrs.get("current_temperature"))
        unit = str(attrs.get("temperature_unit") or "°C")
    else:
        value = _number(raw_state)
        unit = str(attrs.get("unit_of_measurement") or "°C")
    if value is None:
        return item
    if unit in ("°F", "F"):
        value = (value - 32) * 5 / 9
    elif unit not in ("°C", "C"):
        return item
    item.update({
        "available": True,
        "value_c": round(value, 1),
        "label": f"{_italian_number(value, 1)} °C",
    })
    return item


def temperatures_payload(states: Any,
                         entity_ids: Any) -> dict[str, Any]:
    """Temperature scelte (climate/sensor); vuota = non configurata."""
    ids = entity_ids if isinstance(entity_ids, list) else []
    items = []
    for entity_id in ids:
        state = None
        if states is not None:
            try:
                state = states.get(entity_id)
            except Exception:  # noqa: BLE001
                state = None
        items.append(_temperature_item(state, entity_id))
    return {
        "available": any(item["available"] for item in items),
        "configured": bool(ids),
        "name": "Temperature",
        "label": " · ".join(
            f"{item['name']} {item['label']}"
            for item in items if item["available"]),
        "tone": "neutral",
        "items": items,
    }


def module_api(hass: Any, domain: str) -> Any | None:
    """phone_api del modulo da hass.data, o None se assente."""
    data = getattr(hass, "data", None)
    if not isinstance(data, dict):
        return None
    module = data.get(domain)
    if isinstance(module, dict):
        return module.get("phone_api")
    return getattr(module, "phone_api", None)


async def _call(method: Any, values: dict[str, Any]) -> Any:
    """Chiama il metodo del modulo con i soli argomenti che accetta.

    ``values`` mappa nomi logici (user_id, reminder_id, minutes) e
    alias comuni; la firma decide cosa passare. Senza introspezione
    possibile si passa user_id (contratto minimo dichiarato).
    """
    values = {"is_admin": False, **values}
    try:
        params = inspect.signature(method).parameters
    except (TypeError, ValueError):
        params = {}
    if any(p.kind == inspect.Parameter.VAR_KEYWORD
           for p in params.values()):
        kwargs = {k: v for k, v in values.items()
                  if not k.startswith("_")}
        result = method(**kwargs)
    elif params:
        kwargs = {name: values[name] for name in params
                  if name in values}
        result = method(**kwargs)
    else:
        result = method(values.get("user_id"))
    if inspect.isawaitable(result):
        result = await result
    return result


def _summary_values(user_id: str) -> dict[str, Any]:
    return {"user_id": user_id}


async def module_summary(hass: Any, domain: str, user_id: str,
                         label: str) -> dict[str, Any]:
    """Riepilogo di un modulo; assente/errore => available False."""
    api = module_api(hass, domain)
    if api is None or not hasattr(api, "async_summary"):
        return {
            "available": False,
            "configured": False,
            "error": f"{label} non disponibile in Home Assistant.",
        }
    try:
        result = await _call(api.async_summary,
                             _summary_values(user_id))
    except PermissionError:
        return {"available": False, "configured": True,
                "error": f"{label}: accesso non consentito."}
    except Exception:  # noqa: BLE001 - mai rompere l'aggregazione
        _LOGGER.exception("Habix Confirm: riepilogo %s fallito", label)
        return {"available": False, "configured": True,
                "error": f"{label} momentaneamente non disponibile."}
    if not isinstance(result, dict):
        return {"available": False, "configured": True,
                "error": f"{label}: risposta non valida."}
    out = dict(result)
    out.setdefault("available", True)
    out.setdefault("configured", True)
    return out


async def async_home_payload(hass: Any, options: Any,
                             user_id: str) -> dict[str, Any]:
    """Payload GET /phone/home: rifiuti + promemoria + Casa."""
    opts = clean_options(options)
    states = getattr(hass, "states", None)

    def _state(entity_id: str | None) -> Any:
        if not entity_id or states is None:
            return None
        try:
            return states.get(entity_id)
        except Exception:  # noqa: BLE001
            return None

    waste = await module_summary(hass, WASTE_DOMAIN, user_id,
                                 "Rifiuti")
    reminders = await module_summary(hass, REMINDER_DOMAIN, user_id,
                                     "Promemoria")
    home = {
        "alarm": entity_payload(
            _state(opts.get(OPT_ALARM_ENTITY)),
            opts.get(OPT_ALARM_ENTITY), "alarm"),
        "garage": entity_payload(
            _state(opts.get(OPT_GARAGE_COVER_ENTITY)),
            opts.get(OPT_GARAGE_COVER_ENTITY), "garage"),
        "gate": entity_payload(
            _state(opts.get(OPT_GATE_LOCK_ENTITY)),
            opts.get(OPT_GATE_LOCK_ENTITY), "gate"),
        "power": power_payload(
            _state(opts.get(OPT_POWER_ENTITY)),
            opts.get(OPT_POWER_ENTITY)),
        "lights": lights_payload(states),
        "temperatures": temperatures_payload(
            states, opts.get(OPT_TEMPERATURE_ENTITIES)),
    }
    return {
        "ok": True,
        "waste": waste,
        "reminders": reminders,
        "home": home,
        # Vista Android Auto: stesse sezioni Casa + rifiuti, così
        # l'app in auto legge un solo oggetto e mostra solo le
        # sezioni available (niente sorgente = niente riga).
        "car": {**home, "waste": waste},
    }


async def module_action(hass: Any, domain: str,
                        method_names: tuple[str, ...],
                        values: dict[str, Any],
                        label: str,
                        value_error_status: int = 409
                        ) -> dict[str, Any]:
    """Delega un'azione al phone_api del modulo, errori onesti.

    L'idempotenza è responsabilità del modulo (ripetere «fuori» o
    «fatto» non deve duplicare nulla); qui si traduce solo l'esito.
    """
    api = module_api(hass, domain)
    if api is None:
        raise PhoneHomeError(
            503, f"{label} non disponibile in Home Assistant.")
    method = None
    for name in method_names:
        candidate = getattr(api, name, None)
        if callable(candidate):
            method = candidate
            break
    if method is None:
        raise PhoneHomeError(
            503, f"{label} non supporta questa azione dal telefono.")
    try:
        result = await _call(method, values)
    except PermissionError as err:
        raise PhoneHomeError(
            403, str(err) or "Azione non consentita per questo "
            "utente.") from err
    except (LookupError, KeyError) as err:
        raise PhoneHomeError(
            404, "Elemento non trovato.") from err
    except ValueError as err:
        # Moduli Habix: ValueError = inesistente (Reminder Hub) o
        # azione non coerente con lo stato (Rifiuti: ritirato prima
        # di fuori, fuori troppo presto, ...). Messaggio italiano
        # del modulo conservato.
        message = str(err) or "Azione non possibile."
        lowered = message.lower()
        status = 404 if ("inesistent" in lowered
                         or "non trovat" in lowered) \
            else value_error_status
        raise PhoneHomeError(status, message) from err
    except PhoneHomeError:
        raise
    except Exception as err:  # noqa: BLE001
        _LOGGER.exception("Habix Confirm: azione %s fallita", label)
        raise PhoneHomeError(
            503, f"{label} momentaneamente non disponibile.") from err
    if isinstance(result, dict):
        if result.get("ok") is False:
            status = result.get("status") or result.get("code")
            if status not in (400, 403, 404, 409, 503):
                status = 503
            raise PhoneHomeError(
                int(status),
                str(result.get("error") or result.get("message")
                    or "Azione non riuscita."))
        out = dict(result)
        out.setdefault("ok", True)
        return out
    if result is False:
        raise PhoneHomeError(404, "Elemento non trovato.")
    return {"ok": True}


def reminder_values(reminder_id: str, user_id: str,
                    minutes: int | None = None) -> dict[str, Any]:
    """Valori per le azioni promemoria, con alias di nome parametro."""
    values: dict[str, Any] = {
        "reminder_id": reminder_id,
        "occurrence_id": reminder_id,
        "occ_id": reminder_id,
        "id": reminder_id,
        "user_id": user_id,
    }
    if minutes is not None:
        values["minutes"] = minutes
        values["snooze_minutes"] = minutes
    return values


def clean_reminder_create(
    body: Any, now: datetime | None = None
) -> dict[str, str]:
    """Valida la creazione promemoria da telefono (Condividi).

    Ritorna ``{title, message, due_at}`` ripuliti; ``due_at`` resta
    la stringa ISO ricevuta (con fuso) per il modulo proprietario.
    Errori: PhoneHomeError 400 con messaggio italiano.
    """
    if not isinstance(body, dict):
        raise PhoneHomeError(400, "Richiesta non valida.")
    title = " ".join(str(body.get("title") or "").split())
    if not title:
        raise PhoneHomeError(400, "Scrivi il titolo del promemoria.")
    if len(title) > 80:
        raise PhoneHomeError(
            400, "Titolo troppo lungo: massimo 80 caratteri.")
    message = str(body.get("message") or "").strip()
    if len(message) > 300:
        raise PhoneHomeError(
            400, "Nota troppo lunga: massimo 300 caratteri.")
    due_raw = str(body.get("due_at") or "").strip()
    try:
        due = datetime.fromisoformat(due_raw.replace("Z", "+00:00"))
    except ValueError:
        raise PhoneHomeError(
            400, "Data e ora non valide.") from None
    if due.tzinfo is None:
        raise PhoneHomeError(
            400, "Data e ora senza fuso orario: riprova dall'app.")
    current = now or datetime.now(timezone.utc)
    if due <= current - timedelta(minutes=1):
        raise PhoneHomeError(
            400, "Data e ora sono già passate: scegli un momento "
            "futuro.")
    return {"title": title, "message": message, "due_at": due_raw}


def reminder_create_values(
    cleaned: dict[str, str], user_id: str
) -> dict[str, Any]:
    """Valori per async_create del modulo, con alias di parametro."""
    return {
        "user_id": user_id,
        "title": cleaned["title"],
        "message": cleaned["message"],
        "notes": cleaned["message"],
        "due_at": cleaned["due_at"],
        "when": cleaned["due_at"],
        "datetime": cleaned["due_at"],
    }
