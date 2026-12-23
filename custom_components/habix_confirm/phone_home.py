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


class PhoneHomeError(Exception):
    """Errore onesto verso il telefono, con status HTTP."""

    def __init__(self, status: int, message: str) -> None:
        super().__init__(message)
        self.status = status
        self.message = message


def clean_options(raw: Any) -> dict[str, str]:
    """Opzioni Casa ripulite: solo entità non vuote, nessun default."""
    out: dict[str, str] = {}
    if isinstance(raw, dict):
        for key in (OPT_ALARM_ENTITY, OPT_GARAGE_COVER_ENTITY):
            value = raw.get(key)
            if isinstance(value, str) and value.strip():
                out[key] = value.strip()
    return out


def entity_payload(state: Any, entity_id: str | None,
                   kind: str) -> dict[str, Any]:
    """Sezione allarme/basculante con etichetta italiana e tono."""
    default_name = "Allarme" if kind == "alarm" else "Basculante"
    labels = _ALARM_LABELS if kind == "alarm" else _GARAGE_LABELS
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
    return {
        "ok": True,
        "waste": waste,
        "reminders": reminders,
        "home": {
            "alarm": entity_payload(
                _state(opts.get(OPT_ALARM_ENTITY)),
                opts.get(OPT_ALARM_ENTITY), "alarm"),
            "garage": entity_payload(
                _state(opts.get(OPT_GARAGE_COVER_ENTITY)),
                opts.get(OPT_GARAGE_COVER_ENTITY), "garage"),
        },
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
