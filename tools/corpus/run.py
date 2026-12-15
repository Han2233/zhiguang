"""One-shot collector and offline builder. No jobs survive this command."""
import argparse
from importlib.util import find_spec
import subprocess
import sys
from pathlib import Path
import tempfile

from build import HOME
from check import check

HERE = Path(__file__).resolve().parent


def run(name, *args):
    subprocess.run([sys.executable, "-B", str(HERE / (name + ".py")), *args], check=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--collect", action="store_true", help="Collect if sources aren't cached yet")
    parser.add_argument("--mdn", action="store_true", help="Also request the 36 pilot blobs when collecting")
    parser.add_argument("--cached-wiki", action="store_true", help="Use only cached Wikipedia API and archive responses")
    parser.add_argument("--expand", action="store_true",
                        help="Add more wiki chapters, essays and questions to the original input set")
    opts = parser.parse_args()
    if not opts.collect and (opts.mdn or opts.cached_wiki):
        parser.error("--mdn and --cached-wiki are collection options")
    if opts.collect:
        if not find_spec("mwparserfromhell"):
            parser.error("Install tools/corpus/requirements.txt in a virtual environment")
        run("collect_life")
        run("collect_food")
        run("collect_guides", *(["--mdn"] if opts.mdn else []))
        run("collect_travel")
        run("collect_qa", *(["--cached-reference"] if opts.cached_wiki else []))
        run("collect_books", *(["--cached-only"] if opts.cached_wiki else []))
    if opts.expand:
        run("collect_extra_wiki")
        run("collect_extra_life")
        run("collect_extra_qa", *(["--collect"] if opts.collect else []),
            *(["--cached-reference"] if opts.cached_wiki else []))
    if not (HOME / "input").is_dir():
        parser.error("No cached articles yet. Use --collect on first run.")
    with tempfile.TemporaryDirectory(dir=HOME) as stage:
        work = Path(stage)
        (work / "input").symlink_to(HOME / "input", target_is_directory=True)
        run("build", "--home", work)
        run("passages", "--home", work)
        run("preview", "--input", work / "articles.jsonl", "--output", work / "preview.html")
        check(work)
        # Replacement starts only after the entire new set has passed validation.
        for name in ["articles.jsonl", "core500.jsonl", "cohorts.json", "corpus.sqlite3", "preview.html", "stats.json"]:
            (work / name).replace(HOME / name)
    print(HOME / "preview.html")


if __name__ == "__main__":
    main()
