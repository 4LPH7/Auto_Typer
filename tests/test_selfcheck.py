"""The packaging self-check CI runs against the built exe (`AutoTyper.exe --self-check`)."""

from auto_typer.app import _self_check


def test_self_check_passes_with_the_core_installed():
    assert _self_check() == 0
