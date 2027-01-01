#!/usr/bin/env python3
"""Supporto build Firebase Messaging senza Gradle.

Usato da build-apk.sh SOLO quando google-services.json e' presente
(fornito da Luca dalla console Firebase, mai inventato e mai
committato: vedi .gitignore). Senza quel file questo script non
viene chiamato e la build resta quella storica aapt2+javac+d8.

Cosa fa, in modo deterministico e verificabile:
  1. Legge google-services.json, verifica che il package sia
     it.habix.confirm e genera le risorse stringa che il plugin
     google-services genererebbe con Gradle
     (google_app_id, google_api_key, gcm_defaultSenderId, ...).
  2. Risolve le dipendenze Maven di firebase-messaging (versione
     fissata, override con --messaging-version) dai POM ufficiali
     Google Maven / Maven Central, scarica AAR/JAR in cache
     locale (.firebase-cache) verificando lo SHA-1 pubblicato.
  3. Estrae classes.jar e res/ dalle AAR.
  4. Unisce manifest principale + frammento FCM + manifest delle
     AAR (permessi, provider, service, receiver, meta-data),
     sostituendo ${applicationId} e dichiarando android:exported
     dove le AAR vecchie lo omettono (richiesto da Android 12+).
     Se piu' AAR dichiarano lo stesso componente (tipico:
     ComponentDiscoveryService), i figli vengono uniti: scartare
     le dichiarazioni successive perde i meta-data dei registrar
     Firebase e a runtime FirebaseMessaging non esiste come
     componente ("Firebase Messaging component is not present",
     bug app 0.5.2).
  5. Scrive inputs.sh per build-apk.sh (manifest unito, cartelle
     res, jar, package per aapt2 --extra-packages).

Limiti dichiarati: non e' Gradle/AGP. Niente shrinker, niente
multidex legacy (minSdk 28 lo gestisce nativamente), risoluzione
versioni "la piu' alta vince" invece della mediazione completa
Maven. La correttezza runtime (init Firebase, consegna push) si
verifica solo con un progetto Firebase reale su un telefono.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import re
import shlex
import shutil
import sys
import urllib.error
import urllib.request
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

ANDROID_NS = "http://schemas.android.com/apk/res/android"
TOOLS_NS = "http://schemas.android.com/tools"
ET.register_namespace("android", ANDROID_NS)

REPOSITORIES = [
    "https://dl.google.com/dl/android/maven2",
    "https://repo.maven.apache.org/maven2",
]
DEFAULT_MESSAGING_VERSION = "24.1.2"

# Dipendenze solo compile-time/annotation che a runtime non servono
# e che possono duplicare classi: escluse esplicitamente.
EXCLUDED = {
    ("com.google.errorprone", "error_prone_annotations"),
    ("org.checkerframework", "checker-qual"),
    ("com.google.j2objc", "j2objc-annotations"),
    ("org.jspecify", "jspecify"),
}


def log(message: str) -> None:
    print(f"[firebase-build] {message}")


def fail(message: str) -> "SystemExit":
    return SystemExit(f"[firebase-build] ERRORE: {message}")


# --------------------------------------------------------------- rete

class Fetcher:
    def __init__(self, cache: Path):
        self.cache = cache
        self.cache.mkdir(parents=True, exist_ok=True)

    def fetch(self, relative: str) -> bytes | None:
        """Scarica da uno dei repository (cache su disco)."""
        cached = self.cache / relative
        if cached.is_file() and cached.stat().st_size > 0:
            return cached.read_bytes()
        for repo in REPOSITORIES:
            url = f"{repo}/{relative}"
            try:
                request = urllib.request.Request(
                    url, headers={"User-Agent": "habix-firebase-build"})
                with urllib.request.urlopen(request, timeout=60) as r:
                    data = r.read()
            except (urllib.error.URLError, TimeoutError):
                continue
            if not data:
                continue
            cached.parent.mkdir(parents=True, exist_ok=True)
            cached.write_bytes(data)
            return data
        return None

    def fetch_artifact(self, relative: str) -> bytes:
        data = self.fetch(relative)
        if data is None:
            raise fail(f"artefatto non trovato nei repository: "
                       f"{relative}")
        # Verifica SHA-1 pubblicato da Maven, se disponibile.
        sha1_data = self.fetch(relative + ".sha1")
        if sha1_data:
            expected = sha1_data.decode("utf-8", "ignore").split()[0]
            actual = hashlib.sha1(data).hexdigest()
            if expected.lower() != actual.lower():
                raise fail(f"SHA-1 non corrisponde per {relative}: "
                           f"atteso {expected}, ottenuto {actual}")
        return data


def maven_path(group: str, artifact: str, version: str,
               filename: str) -> str:
    return (f"{group.replace('.', '/')}/{artifact}/{version}/"
            f"{filename}")


# ------------------------------------------------------------ POM/Maven

def local(tag: str) -> str:
    return tag.rsplit("}", 1)[-1]


def children(element, name: str):
    return [c for c in element if local(c.tag) == name]


def child(element, name: str):
    for c in element:
        if local(c.tag) == name:
            return c
    return None


def child_text(element, name: str) -> str | None:
    node = child(element, name)
    if node is None or node.text is None:
        return None
    return node.text.strip()


class Pom:
    def __init__(self, fetcher: Fetcher, group: str, artifact: str,
                 version: str):
        self.group = group
        self.artifact = artifact
        self.version = version
        relative = maven_path(group, artifact, version,
                              f"{artifact}-{version}.pom")
        data = fetcher.fetch(relative)
        if data is None:
            raise fail(f"POM non trovato: {group}:{artifact}:{version}")
        root = ET.fromstring(data)
        self.packaging = child_text(root, "packaging") or "jar"
        self.properties: dict[str, str] = {
            "project.groupId": group,
            "project.artifactId": artifact,
            "project.version": version,
            "pom.groupId": group,
            "pom.version": version,
        }
        self.dependency_management: dict[tuple[str, str], str] = {}
        self.dependencies: list[dict] = []

        parent = child(root, "parent")
        if parent is not None:
            p_group = child_text(parent, "groupId")
            p_artifact = child_text(parent, "artifactId")
            p_version = child_text(parent, "version")
            if p_group and p_artifact and p_version:
                parent_pom = Pom(fetcher, p_group, p_artifact,
                                 p_version)
                self.properties.update(parent_pom.properties)
                self.dependency_management.update(
                    parent_pom.dependency_management)

        props = child(root, "properties")
        if props is not None:
            for prop in props:
                if prop.text:
                    self.properties[local(prop.tag)] = prop.text.strip()
        # Le proprieta' del progetto vincono su quelle del parent.
        self.properties.update({
            "project.groupId": group,
            "project.artifactId": artifact,
            "project.version": version,
        })

        management = child(root, "dependencyManagement")
        if management is not None:
            deps = child(management, "dependencies")
            if deps is not None:
                for dep in children(deps, "dependency"):
                    key = (self._resolve(child_text(dep, "groupId")),
                           self._resolve(child_text(dep, "artifactId")))
                    version_value = self._resolve(
                        child_text(dep, "version"))
                    if key[0] and key[1] and version_value:
                        self.dependency_management[key] = version_value

        deps = child(root, "dependencies")
        if deps is not None:
            for dep in children(deps, "dependency"):
                self.dependencies.append({
                    "group": self._resolve(child_text(dep, "groupId")),
                    "artifact": self._resolve(
                        child_text(dep, "artifactId")),
                    "version": self._resolve(
                        child_text(dep, "version")),
                    "scope": child_text(dep, "scope") or "compile",
                    "type": child_text(dep, "type") or "jar",
                    "optional": (child_text(dep, "optional")
                                 or "false").lower() == "true",
                })

    def _resolve(self, value: str | None) -> str | None:
        if value is None:
            return None
        for _ in range(5):
            match = re.search(r"\$\{([^}]+)\}", value)
            if not match:
                return value
            replacement = self.properties.get(match.group(1))
            if replacement is None:
                return value
            value = value.replace(match.group(0), replacement)
        return value


def clean_version(version: str) -> str:
    """Range Maven a versione singola ([1.4.0]) -> 1.4.0.

    app-projected dichiara app con range [versione]: senza
    normalizzazione il POM cercato sarebbe app-[1.4.0].pom.
    Range veri ([1.0,2.0)) non sono supportati: si prende il
    limite basso dichiarato, scelta deterministica documentata.
    """
    text = version.strip()
    if text[:1] in "[(" and text[-1:] in "])":
        inner = text[1:-1].split(",")[0].strip()
        return inner or text
    return text


def version_key(version: str) -> tuple:
    parts = re.split(r"[.\-]", version)
    key = []
    for part in parts:
        key.append((0, int(part), "") if part.isdigit()
                   else (1, 0, part))
    return tuple(key)


def resolve_dependencies(
        fetcher: Fetcher, group: str, artifact: str,
        version: str,
        extra_roots: tuple[tuple[str, str, str], ...] = (),
) -> dict[tuple[str, str], dict]:
    """BFS sui POM: scope compile/runtime, niente optional/test.

    ``extra_roots`` aggiunge radici allo stesso grafo (Android
    Auto + Firebase in un'unica risoluzione: la versione piu' alta
    vince una volta sola, niente classi duplicate in d8).
    """
    resolved: dict[tuple[str, str], dict] = {}
    queue = [(group, artifact, version, "aar")] + [
        (root_group, root_artifact, root_version, "aar")
        for root_group, root_artifact, root_version in extra_roots]
    while queue:
        dep_group, dep_artifact, dep_version, dep_type = queue.pop(0)
        dep_version = clean_version(dep_version)
        key = (dep_group, dep_artifact)
        if key in EXCLUDED:
            continue
        existing = resolved.get(key)
        if existing and version_key(existing["version"]) >= \
                version_key(dep_version):
            continue
        pom = Pom(fetcher, dep_group, dep_artifact, dep_version)
        resolved[key] = {
            "group": dep_group,
            "artifact": dep_artifact,
            "version": dep_version,
            "type": dep_type,
            "packaging": pom.packaging,
        }
        for dep in pom.dependencies:
            if dep["scope"] in ("test", "provided", "system",
                                "import") or dep["optional"]:
                continue
            if not dep["group"] or not dep["artifact"]:
                continue
            dep_version_value = dep["version"] or \
                pom.dependency_management.get(
                    (dep["group"], dep["artifact"]))
            if not dep_version_value or "${" in dep_version_value:
                log(f"dipendenza senza versione risolvibile, "
                    f"saltata: {dep['group']}:{dep['artifact']}")
                continue
            queue.append((dep["group"], dep["artifact"],
                          dep_version_value, dep["type"]))
    return resolved


# ------------------------------------------------- google-services.json

def google_services_resources(path: Path, app_id: str) -> dict:
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except Exception as error:
        raise fail(f"google-services.json illeggibile: {error}")
    project = data.get("project_info") or {}
    client = None
    for candidate in data.get("client") or []:
        info = candidate.get("client_info") or {}
        android_info = info.get("android_client_info") or {}
        if android_info.get("package_name") == app_id:
            client = candidate
            break
    if client is None:
        raise fail(
            f"google-services.json non contiene un client Android "
            f"per il package {app_id}: scarica quello giusto dalla "
            f"console Firebase (app Android Habix Home).")
    info = client.get("client_info") or {}
    api_keys = client.get("api_key") or []
    resources = {
        "google_app_id": info.get("mobilesdk_app_id"),
        "google_api_key": (api_keys[0].get("current_key")
                           if api_keys else None),
        "gcm_defaultSenderId": project.get("project_number"),
        "project_id": project.get("project_id"),
        "google_storage_bucket": project.get("storage_bucket"),
        "firebase_database_url": project.get("firebase_url"),
    }
    missing = [name for name in
               ("google_app_id", "google_api_key",
                "gcm_defaultSenderId", "project_id")
               if not resources.get(name)]
    if missing:
        raise fail("google-services.json incompleto, mancano: "
                   + ", ".join(missing))
    resources["google_crash_reporting_api_key"] = \
        resources["google_api_key"]
    return {k: v for k, v in resources.items() if v}


def write_values_xml(path: Path, resources: dict) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    root = ET.Element("resources")
    for name in sorted(resources):
        node = ET.SubElement(root, "string", {"name": name})
        node.text = str(resources[name])
    ET.ElementTree(root).write(path, encoding="utf-8",
                               xml_declaration=True)


# ------------------------------------------------------- merge manifest

def android_attr(name: str) -> str:
    return f"{{{ANDROID_NS}}}{name}"


def merge_manifest(main_path: Path, fragment_path: Path,
                   aar_manifests: list[Path], app_id: str,
                   out_path: Path) -> None:
    main = ET.parse(main_path)
    root = main.getroot()
    application = child(root, "application")
    if application is None:
        raise fail("manifest principale senza <application>")

    existing_permissions = {
        node.get(android_attr("name"))
        for node in children(root, "uses-permission")}
    existing_features = {
        node.get(android_attr("name"))
        for node in children(root, "uses-feature")}

    def component_key(node) -> tuple[str, str | None]:
        return (local(node.tag), node.get(android_attr("name")))

    existing_components = {component_key(node): node
                           for node in application}
    # Registrar dichiarati dalle AAR: a merge finito devono
    # esserci tutti, altrimenti la build si ferma invece di
    # produrre un APK che a runtime non trova i componenti.
    expected_registrars: set[str] = set()

    def merge_duplicate(existing, incoming) -> None:
        """Unisce una dichiarazione duplicata in quella presente.

        Le AAR Firebase dichiarano tutte lo stesso
        ComponentDiscoveryService, ciascuna con i meta-data dei
        propri registrar: tenere solo la prima (bug 0.5.2)
        lasciava nel manifest il solo FirebaseCommonKtxRegistrar
        e FirebaseMessaging.getInstance() esplodeva con
        "Firebase Messaging component is not present".
        """
        for attr, value in incoming.attrib.items():
            if attr not in existing.attrib:
                existing.set(attr, value)
            elif (attr == android_attr("directBootAware")
                    and value == "true"):
                existing.set(attr, "true")
        existing_meta = {
            node.get(android_attr("name"))
            for node in children(existing, "meta-data")}
        existing_signatures = {
            ET.tostring(node) for node in existing
            if local(node.tag) != "meta-data"}
        for node in incoming:
            if local(node.tag) == "meta-data":
                name = node.get(android_attr("name"))
                if name not in existing_meta:
                    existing_meta.add(name)
                    existing.append(node)
            elif ET.tostring(node) not in existing_signatures:
                existing_signatures.add(ET.tostring(node))
                existing.append(node)

    def merge_from(manifest_path: Path) -> None:
        other_root = ET.parse(manifest_path).getroot()
        for node in children(other_root, "uses-permission"):
            name = node.get(android_attr("name"))
            if name and name not in existing_permissions:
                existing_permissions.add(name)
                root.insert(0, clean_node(node, app_id))
        for node in children(other_root, "uses-feature"):
            name = node.get(android_attr("name"))
            if name and name not in existing_features:
                existing_features.add(name)
                root.insert(0, clean_node(node, app_id))
        other_app = child(other_root, "application")
        if other_app is None:
            return
        for node in other_app:
            if local(node.tag) not in (
                    "activity", "activity-alias", "service",
                    "receiver", "provider", "meta-data",
                    "uses-library"):
                continue
            key = component_key(node)
            # Il servizio FCM base della libreria dichiara lo
            # stesso intent-filter MESSAGING_EVENT del nostro
            # DoorbellFirebaseMessagingService (sottoclasse):
            # lasciarli entrambi rende ambiguo a chi Android/FCM
            # consegna onNewToken e messaggi. La sottoclasse
            # eredita tutto: il base si scarta.
            if key == ("service",
                       "com.google.firebase.messaging."
                       "FirebaseMessagingService"):
                continue
            if key == ("service", "com.google.firebase.components."
                       "ComponentDiscoveryService"):
                for meta in children(node, "meta-data"):
                    name = meta.get(android_attr("name"))
                    if name:
                        expected_registrars.add(name)
            cleaned = clean_node(node, app_id)
            existing = existing_components.get(key)
            if existing is not None:
                merge_duplicate(existing, cleaned)
                continue
            existing_components[key] = cleaned
            application.append(cleaned)

    # Prima il frammento nostro (servizio FCM), poi le AAR.
    if fragment_path.is_file():
        merge_from(fragment_path)
    for manifest_path in aar_manifests:
        merge_from(manifest_path)

    discovery = existing_components.get(
        ("service", "com.google.firebase.components."
         "ComponentDiscoveryService"))
    present_registrars = (
        {meta.get(android_attr("name"))
         for meta in children(discovery, "meta-data")}
        if discovery is not None else set())
    missing_registrars = expected_registrars - present_registrars
    if missing_registrars:
        raise fail(
            "merge manifest incompleto: registrar Firebase persi "
            + ", ".join(sorted(missing_registrars)))

    out_path.parent.mkdir(parents=True, exist_ok=True)
    main.write(out_path, encoding="utf-8", xml_declaration=True)


def clean_node(node, app_id: str):
    """Copia profonda: ${applicationId} sostituito, tools:* via,
    android:exported esplicito dove manca (Android 12+)."""
    import copy
    node = copy.deepcopy(node)
    for element in node.iter():
        for attr in list(element.attrib):
            if attr.startswith(f"{{{TOOLS_NS}}}"):
                del element.attrib[attr]
            elif "${applicationId}" in element.attrib[attr]:
                element.attrib[attr] = element.attrib[attr].replace(
                    "${applicationId}", app_id)
    if local(node.tag) in ("activity", "service", "receiver",
                           "provider", "activity-alias"):
        if node.get(android_attr("exported")) is None:
            has_filter = child(node, "intent-filter") is not None
            node.set(android_attr("exported"),
                     "true" if has_filter else "false")
    return node


# ------------------------------------------------------- build inputs

def build_inputs(*, out: Path, cache: Path, main_manifest: Path,
                 fragment: Path | None, app_id: str,
                 resolved: dict[tuple[str, str], dict],
                 extra_res_dirs: list[Path] | None = None,
                 inputs_prefix: str = "FCM") -> Path:
    """Estrae AAR/JAR risolti, unisce manifest, scrive inputs.sh.

    Condiviso da firebase_build (solo FCM) e car_build (Android
    Auto, con Firebase nello stesso grafo se presente).
    """
    if out.exists():
        shutil.rmtree(out)
    (out / "jars").mkdir(parents=True)
    (out / "res").mkdir(parents=True)

    fetcher = Fetcher(cache)
    jars: list[Path] = []
    # Risorse extra (google-services) copiate dentro out: inputs.sh
    # deve puntare a percorsi che restano dopo la build.
    res_dirs: list[Path] = []
    for index, extra in enumerate(extra_res_dirs or []):
        copied = out / "res" / f"extra-{index}"
        shutil.copytree(extra, copied)
        res_dirs.append(copied)
    packages: list[str] = []
    aar_manifests: list[Path] = []

    for dep in sorted(resolved.values(),
                      key=lambda d: (d["group"], d["artifact"])):
        group, artifact, version = (dep["group"], dep["artifact"],
                                    dep["version"])
        if dep["packaging"] == "pom" and dep["type"] == "pom":
            continue
        extensions = (["aar", "jar"] if dep["type"] == "aar"
                      or dep["packaging"] == "aar"
                      else ["jar", "aar"])
        data = None
        used_ext = None
        for ext in extensions:
            relative = maven_path(group, artifact, version,
                                  f"{artifact}-{version}.{ext}")
            candidate = fetcher.fetch(relative)
            if candidate is not None:
                # Verifica SHA-1 sull'artefatto scelto.
                sha1_data = fetcher.fetch(relative + ".sha1")
                if sha1_data:
                    expected = sha1_data.decode(
                        "utf-8", "ignore").split()[0]
                    actual = hashlib.sha1(candidate).hexdigest()
                    if expected.lower() != actual.lower():
                        raise fail(
                            f"SHA-1 non corrisponde per {relative}")
                data, used_ext = candidate, ext
                break
        if data is None:
            raise fail(f"artefatto non trovato: "
                       f"{group}:{artifact}:{version}")
        stem = f"{group}-{artifact}-{version}"
        if used_ext == "jar":
            jar_path = out / "jars" / f"{stem}.jar"
            jar_path.write_bytes(data)
            jars.append(jar_path)
            continue
        # AAR: classes.jar (+ libs/*.jar), res/, AndroidManifest.
        aar_path = out / f"{stem}.aar"
        aar_path.write_bytes(data)
        with zipfile.ZipFile(aar_path) as archive:
            names = archive.namelist()
            if "classes.jar" in names:
                jar_path = out / "jars" / f"{stem}.jar"
                jar_path.write_bytes(archive.read("classes.jar"))
                jars.append(jar_path)
            for name in names:
                if name.startswith("libs/") and name.endswith(".jar"):
                    jar_path = out / "jars" / (
                        f"{stem}-{Path(name).stem}.jar")
                    jar_path.write_bytes(archive.read(name))
                    jars.append(jar_path)
                if name.startswith("res/") and not name.endswith("/"):
                    target = out / "res" / stem / name[len("res/"):]
                    target.parent.mkdir(parents=True, exist_ok=True)
                    target.write_bytes(archive.read(name))
            if "AndroidManifest.xml" in names:
                manifest_path = out / "manifests" / f"{stem}.xml"
                manifest_path.parent.mkdir(parents=True,
                                           exist_ok=True)
                manifest_path.write_bytes(
                    archive.read("AndroidManifest.xml"))
                aar_manifests.append(manifest_path)
                package = ET.parse(manifest_path).getroot() \
                    .get("package")
                if package and package != app_id \
                        and package not in packages:
                    packages.append(package)
        aar_path.unlink()
        res_dir = out / "res" / stem
        if res_dir.is_dir() and any(res_dir.rglob("*")):
            res_dirs.append(res_dir)

    merged = out / "merged" / "AndroidManifest.xml"
    merge_manifest(main_manifest,
                   fragment or Path("/nonexistent-fragment.xml"),
                   aar_manifests, app_id, merged)
    log(f"manifest unito: {len(aar_manifests)} AAR, "
        f"{len(jars)} jar, {len(res_dirs)} cartelle res")

    inputs = out / "inputs.sh"
    inputs.write_text(
        f"{inputs_prefix}_MANIFEST="
        + shlex.quote(str(merged.resolve())) + "\n"
        + f"{inputs_prefix}_RES_DIRS=" + shlex.quote(
            ":".join(str(p.resolve()) for p in res_dirs)) + "\n"
        + f"{inputs_prefix}_JARS=" + shlex.quote(
            ":".join(str(p.resolve()) for p in jars)) + "\n"
        + f"{inputs_prefix}_PACKAGES=" + shlex.quote(
            ":".join(packages)) + "\n",
        encoding="utf-8")
    log(f"input build scritti in {inputs}")
    return inputs


# ----------------------------------------------------------------- main

def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--google-services", required=True)
    parser.add_argument("--main-manifest", required=True)
    parser.add_argument("--fragment", required=True)
    parser.add_argument("--out", required=True)
    parser.add_argument("--cache", required=True)
    parser.add_argument("--app-id", default="it.habix.confirm")
    parser.add_argument("--messaging-version",
                        default=DEFAULT_MESSAGING_VERSION)
    args = parser.parse_args()

    out = Path(args.out)
    if out.exists():
        shutil.rmtree(out)
    out.mkdir(parents=True)
    resources = google_services_resources(
        Path(args.google_services), args.app_id)
    google_res = out / "res-google"
    write_values_xml(google_res / "values" / "google_services.xml",
                     resources)
    log(f"google-services.json ok per {args.app_id} "
        f"(progetto {resources['project_id']})")

    fetcher = Fetcher(Path(args.cache))
    resolved = resolve_dependencies(
        fetcher, "com.google.firebase", "firebase-messaging",
        args.messaging_version)
    log(f"firebase-messaging {args.messaging_version}: "
        f"{len(resolved)} artefatti risolti")
    # build_inputs ricrea out: la cartella res-google va preservata
    # fuori da out e ripassata come extra.
    preserved = out.parent / (out.name + "-res-google")
    if preserved.exists():
        shutil.rmtree(preserved)
    shutil.move(str(google_res), str(preserved))
    try:
        build_inputs(
            out=out, cache=Path(args.cache),
            main_manifest=Path(args.main_manifest),
            fragment=Path(args.fragment), app_id=args.app_id,
            resolved=resolved, extra_res_dirs=[preserved],
            inputs_prefix="FCM")
    finally:
        shutil.rmtree(preserved, ignore_errors=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
