"""Builds deterministic documentation seeds from structured discovery files."""

from __future__ import annotations

import argparse
import html
import html.parser
import ipaddress
import pathlib
import re
import sys
import urllib.parse
import xml.etree.ElementTree as element_tree

SUPPORTED_SEED_DOCUMENT_TYPES = ("xml-sitemap", "html-links")
REMOTE_URL_MINIMUM_PORT = 1
REMOTE_URL_MAXIMUM_PORT = 65535
DOCUMENTATION_URL_ASCII_CONTROL_MAXIMUM = 0x1F
DOCUMENTATION_URL_ASCII_DELETE_CHARACTER = 0x7F
# Per https://www.sitemaps.org/protocol.html, an uncompressed sitemap is capped at 52,428,800 bytes.
MAXIMUM_XML_SITEMAP_BYTES = 52_428_800
MAXIMUM_PLAIN_TEXT_DOCUMENT_BYTES = 33_554_432


class DocumentationLinkParser(html.parser.HTMLParser):
    """Collects hyperlink targets without interpreting HTML through regular expressions."""

    def __init__(self) -> None:
        super().__init__(convert_charrefs=True)
        self.discovered_urls: list[str] = []

    def handle_starttag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        if tag.casefold() != "a":
            return
        for attribute_name, attribute_text in attrs:
            if attribute_name.casefold() == "href" and attribute_text is not None:
                self.discovered_urls.append(attribute_text)


class DocumentationIdentityParser(html.parser.HTMLParser):
    """Collects visible text and declared documentation versions for publication checks."""

    def __init__(self) -> None:
        super().__init__(convert_charrefs=True)
        self.declared_versions: list[str] = []
        self.visible_text_segments: list[str] = []
        self.hidden_element_depth = 0

    def handle_starttag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        normalized_tag = tag.casefold()
        if normalized_tag in ("script", "style"):
            self.hidden_element_depth += 1
        if normalized_tag != "meta":
            return
        normalized_attributes = {
            attribute_name.casefold(): attribute_text
            for attribute_name, attribute_text in attrs
            if attribute_text is not None
        }
        if normalized_attributes.get("name", "").casefold() == "version":
            metadata_version = normalized_attributes.get("content")
            if metadata_version:
                self.declared_versions.append(metadata_version.strip())

    def handle_endtag(self, tag: str) -> None:
        if tag.casefold() in ("script", "style") and self.hidden_element_depth > 0:
            self.hidden_element_depth -= 1

    def handle_data(self, data: str) -> None:
        if self.hidden_element_depth == 0 and data.strip():
            self.visible_text_segments.append(data.strip())


class ArticleVisibleTextParser(html.parser.HTMLParser):
    """Collects normalized visible text from a page's article boundary."""

    def __init__(self) -> None:
        super().__init__(convert_charrefs=True)
        self.article_depth = 0
        self.hidden_element_depth = 0
        self.visible_text_segments: list[str] = []

    def handle_starttag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        normalized_tag = tag.casefold()
        if normalized_tag == "article":
            self.article_depth += 1
        elif self.article_depth > 0 and normalized_tag in ("script", "style"):
            self.hidden_element_depth += 1

    def handle_endtag(self, tag: str) -> None:
        normalized_tag = tag.casefold()
        if normalized_tag in ("script", "style") and self.hidden_element_depth > 0:
            self.hidden_element_depth -= 1
        elif normalized_tag == "article" and self.article_depth > 0:
            self.article_depth -= 1

    def handle_data(self, data: str) -> None:
        if self.article_depth > 0 and self.hidden_element_depth == 0 and data.strip():
            self.visible_text_segments.append(data.strip())


def read_documentation_identity(documentation_page: pathlib.Path) -> DocumentationIdentityParser:
    """Parses one documentation page for structured publication identity signals."""
    identity_parser = DocumentationIdentityParser()
    identity_parser.feed(documentation_page.read_text(encoding="utf-8"))
    identity_parser.close()
    return identity_parser


class SitemapDoctypeRejectingTreeBuilder(element_tree.TreeBuilder):
    """Rejects sitemap document types before declared entities can enter a parsed tree."""

    def doctype(
        self,
        _document_type_name: str,
        _public_identifier: str | None,
        _system_identifier: str | None,
    ) -> None:
        raise ValueError("XML sitemap must not declare a DOCTYPE")


def read_xml_sitemap_urls(discovery_file: pathlib.Path) -> list[str]:
    """Reads a protocol-bounded sitemap with no document type declaration."""
    if discovery_file.stat().st_size > MAXIMUM_XML_SITEMAP_BYTES:
        raise ValueError(
            f"XML sitemap exceeds {MAXIMUM_XML_SITEMAP_BYTES} bytes: {discovery_file}"
        )
    with discovery_file.open("rb") as sitemap_stream:
        sitemap_xml_bytes = sitemap_stream.read(MAXIMUM_XML_SITEMAP_BYTES + 1)
    if len(sitemap_xml_bytes) > MAXIMUM_XML_SITEMAP_BYTES:
        raise ValueError(
            f"XML sitemap exceeds {MAXIMUM_XML_SITEMAP_BYTES} bytes: {discovery_file}"
        )
    sitemap_parser = element_tree.XMLParser(target=SitemapDoctypeRejectingTreeBuilder())
    sitemap_root = element_tree.fromstring(sitemap_xml_bytes, parser=sitemap_parser)
    discovered_urls: list[str] = []
    for location_element in sitemap_root.iter():
        element_name = location_element.tag.rsplit("}", 1)[-1]
        if element_name == "loc" and location_element.text is not None:
            discovered_urls.append(location_element.text.strip())
    return discovered_urls


def read_html_links_urls(discovery_file: pathlib.Path) -> list[str]:
    """Reads anchor targets from a tolerant structured HTML parser."""
    link_parser = DocumentationLinkParser()
    link_parser.feed(discovery_file.read_text(encoding="utf-8"))
    link_parser.close()
    return link_parser.discovered_urls


def seed_url_to_mirror_path(seed_url: str, cut_directories: int) -> str:
    """Projects a canonical HTML URL onto Wget2's no-host, cut-directory mirror path."""
    require_remote_url(seed_url, allow_http=False, require_trailing_slash=False)
    parsed_seed_url = urllib.parse.urlsplit(seed_url)
    decoded_path_segments = [
        urllib.parse.unquote(path_segment)
        for path_segment in parsed_seed_url.path.removeprefix("/").split("/")
    ]
    if parsed_seed_url.path.endswith("/"):
        decoded_path_segments[-1] = "index.html"
    if len(decoded_path_segments) <= cut_directories:
        raise ValueError(f"Seed URL has fewer path segments than --cut-directories: {seed_url}")
    mirror_path_segments = decoded_path_segments[cut_directories:]
    if any(
        not path_segment
        or path_segment in (".", "..")
        or "/" in path_segment
        or "\\" in path_segment
        or any(character.isspace() for character in path_segment)
        or has_ascii_control_character(path_segment)
        for path_segment in mirror_path_segments
    ):
        raise ValueError(f"Seed URL has an unsafe mirror path: {seed_url}")
    if not mirror_path_segments[-1].lower().endswith((".html", ".htm")):
        mirror_path_segments[-1] += ".html"
    return "/".join(mirror_path_segments)


def prefer_directory_urls(seed_urls: list[str]) -> list[str]:
    """Drops an extensionless alias when the same discovered page has a canonical directory URL."""
    discovered_url_set = set(seed_urls)
    return [
        seed_url
        for seed_url in seed_urls
        if seed_url.endswith("/") or f"{seed_url}/" not in discovered_url_set
    ]


def canonicalize_extensionless_directory_urls(seed_urls: list[str]) -> list[str]:
    """Projects extensionless page aliases onto their canonical directory URLs."""
    canonical_seed_urls: list[str] = []
    for seed_url in seed_urls:
        parsed_seed_url = urllib.parse.urlsplit(seed_url)
        final_path_segment = parsed_seed_url.path.rsplit("/", 1)[-1]
        if final_path_segment and "." not in final_path_segment:
            canonical_seed_urls.append(f"{seed_url}/")
        else:
            canonical_seed_urls.append(seed_url)
    return canonical_seed_urls


def require_remote_url(remote_url: str, allow_http: bool, require_trailing_slash: bool) -> None:
    """Rejects remote URLs that carry credentials or non-path request components."""
    if (
        any(character.isspace() for character in remote_url)
        or has_ascii_control_character(remote_url)
        or "\\" in remote_url
        or '"' in remote_url
        or "?" in remote_url
        or "#" in remote_url
    ):
        raise ValueError(f"Invalid remote URL: {remote_url}")
    try:
        parsed_remote_url = urllib.parse.urlsplit(remote_url)
        parsed_port = parsed_remote_url.port
    except ValueError as invalid_remote_url:
        raise ValueError(f"Invalid remote URL: {remote_url}") from invalid_remote_url
    allowed_schemes = {"https", "http"} if allow_http else {"https"}
    if (
        parsed_remote_url.scheme not in allowed_schemes
        or parsed_remote_url.hostname is None
        or parsed_remote_url.username is not None
        or parsed_remote_url.password is not None
        or not has_valid_remote_authority(parsed_remote_url)
        or (
            parsed_port is not None
            and not REMOTE_URL_MINIMUM_PORT <= parsed_port <= REMOTE_URL_MAXIMUM_PORT
        )
        or (require_trailing_slash and not parsed_remote_url.path.endswith("/"))
    ):
        raise ValueError(f"Invalid remote URL: {remote_url}")


def has_ascii_control_character(documentation_url_text: str) -> bool:
    """Detects C0 and DEL controls prohibited in remote documentation URLs."""
    return any(
        ord(remote_character) <= DOCUMENTATION_URL_ASCII_CONTROL_MAXIMUM
        or ord(remote_character) == DOCUMENTATION_URL_ASCII_DELETE_CHARACTER
        for remote_character in documentation_url_text
    )


def has_valid_remote_authority(parsed_remote_url: urllib.parse.SplitResult) -> bool:
    """Accepts a DNS host or bracketed IPv6 literal with an optional non-empty port."""
    remote_hostname = parsed_remote_url.hostname
    if remote_hostname is None:
        return False

    remote_authority = parsed_remote_url.netloc
    if remote_authority.startswith("["):
        closing_bracket_index = remote_authority.find("]")
        if closing_bracket_index < 0:
            return False
        remote_port_suffix = remote_authority[closing_bracket_index + 1 :]
        if remote_port_suffix and (
            not remote_port_suffix.startswith(":") or not remote_port_suffix.removeprefix(":")
        ):
            return False
        try:
            ipaddress.IPv6Address(remote_hostname)
        except ipaddress.AddressValueError:
            return False
        return True

    if "[" in remote_authority or "]" in remote_authority:
        return False
    if remote_authority.count(":") > 1 or remote_authority.endswith(":"):
        return False
    return has_valid_remote_dns_labels(remote_hostname)


def has_valid_remote_dns_labels(remote_hostname: str) -> bool:
    """Accepts non-empty ASCII DNS labels that begin and end with an alphanumeric character."""
    remote_dns_labels = remote_hostname.split(".")
    return all(
        remote_dns_label
        and remote_dns_label[0] != "-"
        and remote_dns_label[-1] != "-"
        and all(
            remote_dns_character.isascii()
            and (remote_dns_character.isalnum() or remote_dns_character == "-")
            for remote_dns_character in remote_dns_label
        )
        for remote_dns_label in remote_dns_labels
    )


def require_url_prefix(url_prefix: str, allow_http: bool) -> None:
    """Rejects unsafe or non-base URL prefixes before canonical mapping."""
    require_remote_url(url_prefix, allow_http=allow_http, require_trailing_slash=True)


def require_discovery_url(discovery_url: str) -> None:
    """Rejects discovery origins that cannot safely resolve relative links."""
    require_remote_url(discovery_url, allow_http=False, require_trailing_slash=False)


def build_seed_urls(
    discovered_urls: list[str], discovery_url: str, source_prefix: str, canonical_prefix: str
) -> list[str]:
    """Maps only exact-prefix discovery URLs onto the canonical prefix."""
    require_discovery_url(discovery_url)
    require_url_prefix(source_prefix, allow_http=True)
    require_url_prefix(canonical_prefix, allow_http=False)
    seed_urls: set[str] = set()
    for discovered_url in discovered_urls:
        if (
            any(character.isspace() for character in discovered_url)
            or has_ascii_control_character(discovered_url)
        ):
            raise ValueError(f"Discovery URL contains prohibited characters: {discovered_url!r}")
        resolved_url = urllib.parse.urljoin(discovery_url, discovered_url)
        fragmentless_url, _fragment = urllib.parse.urldefrag(resolved_url)
        parsed_source_url = urllib.parse.urlsplit(fragmentless_url)
        queryless_source_url = urllib.parse.urlunsplit(
            (parsed_source_url.scheme, parsed_source_url.netloc, parsed_source_url.path, "", "")
        )
        if not queryless_source_url.startswith(source_prefix):
            continue
        source_suffix = queryless_source_url[len(source_prefix) :]
        decoded_source_path = urllib.parse.unquote(urllib.parse.urlsplit(source_suffix).path)
        if (
            any(character.isspace() for character in decoded_source_path)
            or has_ascii_control_character(decoded_source_path)
        ):
            raise ValueError(f"Unsafe discovery URL path: {discovered_url}")
        source_path_segments = decoded_source_path.split("/")
        if any(path_segment in (".", "..") for path_segment in source_path_segments):
            raise ValueError(f"Unsafe discovery URL path: {discovered_url}")
        seed_urls.add(canonical_prefix + source_suffix)
    if not seed_urls:
        raise ValueError(f"Discovery produced no URLs beneath exact prefix {source_prefix}")
    return sorted(seed_urls)


class _RemoteUrlArguments(argparse.Namespace):
    remote_url: str
    allow_http: bool
    require_trailing_slash: bool


def validate_remote_url_command(command_arguments: list[str]) -> int:
    """Validates one remote URL for shell consumers without duplicating URL grammar."""
    validation_parser = argparse.ArgumentParser()
    validation_parser.add_argument("remote_url")
    validation_parser.add_argument("--allow-http", action="store_true")
    validation_parser.add_argument("--require-trailing-slash", action="store_true")
    validation_arguments = validation_parser.parse_args(command_arguments, namespace=_RemoteUrlArguments())
    require_remote_url(
        validation_arguments.remote_url,
        allow_http=validation_arguments.allow_http,
        require_trailing_slash=validation_arguments.require_trailing_slash,
    )
    return 0


class _MirrorPathArguments(argparse.Namespace):
    seed_url: str
    cut_directories: int


def project_mirror_path_command(command_arguments: list[str]) -> int:
    """Projects one canonical seed URL onto its GNU Wget mirror path."""
    projection_parser = argparse.ArgumentParser()
    projection_parser.add_argument("seed_url")
    projection_parser.add_argument("cut_directories", type=int)
    projection_arguments = projection_parser.parse_args(command_arguments, namespace=_MirrorPathArguments())
    if projection_arguments.cut_directories < 0:
        projection_parser.error("cut_directories cannot be negative")
    print(seed_url_to_mirror_path(projection_arguments.seed_url, projection_arguments.cut_directories))
    return 0


class _MirrorPathsFileArguments(argparse.Namespace):
    input: pathlib.Path
    output: pathlib.Path
    required_prefix: str
    cut_directories: int


def project_mirror_paths_file_command(command_arguments: list[str]) -> int:
    """Projects one canonical seed file onto GNU Wget mirror paths in one process."""
    projection_parser = argparse.ArgumentParser()
    projection_parser.add_argument("--input", required=True, type=pathlib.Path)
    projection_parser.add_argument("--output", required=True, type=pathlib.Path)
    projection_parser.add_argument("--required-prefix", required=True)
    projection_parser.add_argument("--cut-directories", required=True, type=int)
    projection_arguments = projection_parser.parse_args(command_arguments, namespace=_MirrorPathsFileArguments())
    if projection_arguments.cut_directories < 0:
        projection_parser.error("--cut-directories cannot be negative")
    require_remote_url(
        projection_arguments.required_prefix,
        allow_http=False,
        require_trailing_slash=True,
    )
    seed_urls = projection_arguments.input.read_text(encoding="utf-8").splitlines()
    if not seed_urls or any(not seed_url for seed_url in seed_urls):
        raise ValueError("Seed URL file must contain nonempty URL lines")
    if any(not seed_url.startswith(projection_arguments.required_prefix) for seed_url in seed_urls):
        raise ValueError("Seed URL file contains a URL outside its required remote prefix")
    mirror_paths = [
        seed_url_to_mirror_path(seed_url, projection_arguments.cut_directories)
        for seed_url in seed_urls
    ]
    if len(set(mirror_paths)) != len(mirror_paths):
        raise ValueError("Seed URL file maps multiple URLs onto one mirror path")
    projection_arguments.output.write_text(
        "".join(f"{mirror_path}\n" for mirror_path in mirror_paths),
        encoding="utf-8",
    )
    return 0


class _PublishedIdentityArguments(argparse.Namespace):
    root: pathlib.Path
    required_page: pathlib.PurePosixPath | None
    required_text: str | None
    expected_meta_version: str | None


def validate_published_identity_command(command_arguments: list[str]) -> int:
    """Rejects a staged mirror unless its structured identity matches the pinned release."""
    identity_parser = argparse.ArgumentParser()
    identity_parser.add_argument("--root", required=True, type=pathlib.Path)
    identity_parser.add_argument("--required-page", type=pathlib.PurePosixPath)
    identity_parser.add_argument("--required-text")
    identity_parser.add_argument("--expected-meta-version")
    identity_arguments = identity_parser.parse_args(command_arguments, namespace=_PublishedIdentityArguments())
    documentation_root = identity_arguments.root.resolve(strict=True)
    if not documentation_root.is_dir():
        raise ValueError(f"Documentation identity root is not a directory: {documentation_root}")

    if identity_arguments.required_page is not None and identity_arguments.required_text is not None:
        required_page_parts = identity_arguments.required_page.parts
        if (
            identity_arguments.required_page.is_absolute()
            or not required_page_parts
            or any(page_part in ("", ".", "..") for page_part in required_page_parts)
        ):
            raise ValueError("--required-page must be a safe relative path")
        required_page = (documentation_root / pathlib.Path(*required_page_parts)).resolve(strict=True)
        if not required_page.is_relative_to(documentation_root) or not required_page.is_file():
            raise ValueError(f"Required identity page is outside the documentation root: {required_page}")
        required_identity = read_documentation_identity(required_page)
        normalized_visible_text = " ".join(" ".join(required_identity.visible_text_segments).split())
        if identity_arguments.required_text not in normalized_visible_text:
            raise ValueError(
                f"Required publication identity text is absent from {identity_arguments.required_page}"
            )
    elif identity_arguments.required_page is not None or identity_arguments.required_text is not None:
        raise ValueError("--required-page and --required-text must be supplied together")

    if identity_arguments.expected_meta_version is not None:
        declared_versions: set[str] = set()
        for documentation_page in sorted(documentation_root.rglob("*.htm*")):
            if documentation_page.is_file():
                declared_versions.update(
                    read_documentation_identity(documentation_page).declared_versions
                )
        if declared_versions != {identity_arguments.expected_meta_version}:
            raise ValueError(
                "Documentation version metadata must contain only "
                f"{identity_arguments.expected_meta_version}; found {sorted(declared_versions)}"
            )
    return 0


class _PlainTextHtmlArguments(argparse.Namespace):
    input: pathlib.Path
    output: pathlib.Path
    title: str


def wrap_plain_text_html_command(command_arguments: list[str]) -> int:
    """Encodes one bounded UTF-8 text reference as citation-ready HTML without parsing it."""
    wrapping_parser = argparse.ArgumentParser()
    wrapping_parser.add_argument("--input", required=True, type=pathlib.Path)
    wrapping_parser.add_argument("--output", required=True, type=pathlib.Path)
    wrapping_parser.add_argument("--title", required=True)
    wrapping_arguments = wrapping_parser.parse_args(command_arguments, namespace=_PlainTextHtmlArguments())

    if wrapping_arguments.input.stat().st_size > MAXIMUM_PLAIN_TEXT_DOCUMENT_BYTES:
        raise ValueError(
            "Plain-text documentation exceeds the supported HTML transport limit: "
            f"{wrapping_arguments.input}"
        )
    source_text = wrapping_arguments.input.read_text(encoding="utf-8")
    if not source_text.strip():
        raise ValueError("Plain-text documentation must not be empty")
    wrapped_html = (
        "<!doctype html>\n"
        '<html lang="en"><head><meta charset="utf-8">'
        f"<title>{html.escape(wrapping_arguments.title)}</title></head>"
        f"<body><main><article><pre>{html.escape(source_text)}</pre></article></main></body></html>\n"
    )
    wrapping_arguments.output.write_text(wrapped_html, encoding="utf-8")
    return 0


class _RegexMatchArguments(argparse.Namespace):
    regex: str
    candidate: str


def matches_regex_command(command_arguments: list[str]) -> int:
    """Reports whether one candidate string matches a Python regular expression."""
    matching_parser = argparse.ArgumentParser()
    matching_parser.add_argument("--regex", required=True)
    matching_parser.add_argument("--candidate", required=True)
    matching_arguments = matching_parser.parse_args(command_arguments, namespace=_RegexMatchArguments())
    try:
        compiled_documentation_regex = re.compile(matching_arguments.regex)
    except re.error as invalid_documentation_regex:
        print(
            f"Documentation regex is invalid: {invalid_documentation_regex}",
            file=sys.stderr,
        )
        return 2
    return 0 if compiled_documentation_regex.search(matching_arguments.candidate) is not None else 1


class _SitemapIndexArguments(argparse.Namespace):
    input: pathlib.Path
    expected_sitemap_url: str


def validate_sitemap_index_command(command_arguments: list[str]) -> int:
    """Requires a sitemap index to declare exactly the shard this fetcher currently supports."""
    sitemap_index_parser = argparse.ArgumentParser()
    sitemap_index_parser.add_argument("--input", required=True, type=pathlib.Path)
    sitemap_index_parser.add_argument("--expected-sitemap-url", required=True)
    sitemap_index_arguments = sitemap_index_parser.parse_args(command_arguments, namespace=_SitemapIndexArguments())
    require_remote_url(
        sitemap_index_arguments.expected_sitemap_url,
        allow_http=False,
        require_trailing_slash=False,
    )
    declared_sitemap_urls = read_xml_sitemap_urls(sitemap_index_arguments.input)
    if declared_sitemap_urls != [sitemap_index_arguments.expected_sitemap_url]:
        raise ValueError(
            "Sitemap index topology changed; expected exactly "
            f"{sitemap_index_arguments.expected_sitemap_url}, found {declared_sitemap_urls}"
        )
    return 0


class _ArticleTextArguments(argparse.Namespace):
    input: pathlib.Path


def extract_article_text_command(command_arguments: list[str]) -> int:
    """Prints normalized visible text from one HTML article element."""
    extraction_parser = argparse.ArgumentParser()
    extraction_parser.add_argument("--input", required=True, type=pathlib.Path)
    extraction_arguments = extraction_parser.parse_args(command_arguments, namespace=_ArticleTextArguments())
    article_text_parser = ArticleVisibleTextParser()
    article_text_parser.feed(extraction_arguments.input.read_text(encoding="utf-8"))
    article_text_parser.close()
    if not article_text_parser.visible_text_segments:
        raise ValueError("HTML document contains no visible article content")
    print(" ".join(" ".join(article_text_parser.visible_text_segments).split()))
    return 0


class _DocumentationSeedArguments(argparse.Namespace):
    document_type: str
    input: pathlib.Path
    discovery_url: str
    source_prefix: str
    canonical_prefix: str
    reject_regex: str
    output: pathlib.Path
    mirror_path_output: pathlib.Path
    cut_directories: int
    canonicalize_extensionless_directory_urls: bool


def main() -> int:
    if sys.argv[1:2] == ["--validate-remote-url"]:
        return validate_remote_url_command(sys.argv[2:])
    if sys.argv[1:2] == ["--project-mirror-path"]:
        return project_mirror_path_command(sys.argv[2:])
    if sys.argv[1:2] == ["--project-mirror-paths-file"]:
        return project_mirror_paths_file_command(sys.argv[2:])
    if sys.argv[1:2] == ["--validate-published-identity"]:
        return validate_published_identity_command(sys.argv[2:])
    if sys.argv[1:2] == ["--wrap-plain-text-html"]:
        return wrap_plain_text_html_command(sys.argv[2:])
    if sys.argv[1:2] == ["--matches-regex"]:
        return matches_regex_command(sys.argv[2:])
    if sys.argv[1:2] == ["--validate-sitemap-index"]:
        return validate_sitemap_index_command(sys.argv[2:])
    if sys.argv[1:2] == ["--extract-article-text"]:
        return extract_article_text_command(sys.argv[2:])
    argument_parser = argparse.ArgumentParser()
    argument_parser.add_argument("--document-type", required=True, choices=SUPPORTED_SEED_DOCUMENT_TYPES)
    argument_parser.add_argument("--input", required=True, type=pathlib.Path)
    argument_parser.add_argument("--discovery-url", required=True)
    argument_parser.add_argument("--source-prefix", required=True)
    argument_parser.add_argument("--canonical-prefix", required=True)
    argument_parser.add_argument("--reject-regex", default="")
    argument_parser.add_argument("--output", required=True, type=pathlib.Path)
    argument_parser.add_argument("--mirror-path-output", required=True, type=pathlib.Path)
    argument_parser.add_argument("--cut-directories", required=True, type=int)
    argument_parser.add_argument("--canonicalize-extensionless-directory-urls", action="store_true")
    parsed_arguments = argument_parser.parse_args(namespace=_DocumentationSeedArguments())
    if parsed_arguments.cut_directories < 0:
        argument_parser.error("--cut-directories cannot be negative")

    if parsed_arguments.document_type == "xml-sitemap":
        discovered_urls = read_xml_sitemap_urls(parsed_arguments.input)
    else:
        discovered_urls = read_html_links_urls(parsed_arguments.input)
    seed_urls = build_seed_urls(
        discovered_urls,
        parsed_arguments.discovery_url,
        parsed_arguments.source_prefix,
        parsed_arguments.canonical_prefix,
    )
    if parsed_arguments.canonicalize_extensionless_directory_urls:
        seed_urls = canonicalize_extensionless_directory_urls(seed_urls)
    seed_urls = prefer_directory_urls(seed_urls)
    seed_urls = list(dict.fromkeys(seed_urls))
    if parsed_arguments.reject_regex:
        try:
            rejected_seed_url = re.compile(parsed_arguments.reject_regex)
        except re.error as invalid_reject_regex:
            raise ValueError("Documentation seed reject regex is invalid") from invalid_reject_regex
        seed_urls = [seed_url for seed_url in seed_urls if rejected_seed_url.search(seed_url) is None]
        if not seed_urls:
            raise ValueError("Documentation seed reject regex removed every discovered URL")
    mirror_paths = [
        seed_url_to_mirror_path(seed_url, parsed_arguments.cut_directories) for seed_url in seed_urls
    ]
    if len(set(mirror_paths)) != len(mirror_paths):
        raise ValueError("Structured discovery maps multiple URLs onto one mirror path")
    parsed_arguments.output.write_text("".join(f"{seed_url}\n" for seed_url in seed_urls), encoding="utf-8")
    parsed_arguments.mirror_path_output.write_text(
        "".join(f"{mirror_path}\n" for mirror_path in mirror_paths), encoding="utf-8"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
