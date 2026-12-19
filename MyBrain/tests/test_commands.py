import pytest

from mybrain.commands import parse, train_options
from mybrain.common import UserError, parse_number


def test_number_formats():
    # Section 13, test 8.
    assert parse_number("50m") == 50_000_000
    assert parse_number("50M") == 50_000_000
    assert parse_number("50000000") == 50_000_000
    assert parse_number("1.5b") == 1_500_000_000
    assert parse_number("2k") == 2000
    assert parse_number("50,000") == 50_000
    for bad in ("", "abc", "5x", "1..2", "-5m"):
        with pytest.raises(UserError):
            parse_number(bad)


def test_options_in_any_order_and_case():
    a = train_options(parse("/train size=large words=50m hours=3 name=bob"))
    b = train_options(parse("  /TRAIN   name=bob  hours=3   WORDS=50M size=LARGE "))
    assert a == b == {"size": "large", "words": 50_000_000, "hours": 3.0, "name": "bob"}
    assert train_options(parse("/train new size=tiny words=2m")) == {"size": "tiny", "words": 2_000_000, "new": True}
    assert train_options(parse("/train size = small")) == {"size": "small"}


def test_typos_get_suggestions():
    with pytest.raises(UserError, match=r"Unknown command /trian\. Did you mean /train\?"):
        parse("/trian")
    with pytest.raises(UserError, match="Did you mean size="):
        parse("/train sise=tiny")
    with pytest.raises(UserError, match="Did you mean size=tiny"):
        train_options(parse("/train size=tinny"))
    with pytest.raises(UserError, match="Did you mean new"):
        parse("/train nwe")
    with pytest.raises(UserError, match="/help"):
        parse("/xyzzy")


def test_empty_and_plain_text():
    assert parse("") is None
    assert parse("   ") is None
    assert parse(None) is None
    cmd = parse("hello there")
    assert cmd.name is None and cmd.text == "hello there"
    with pytest.raises(UserError):
        parse("/")


def test_bad_values():
    with pytest.raises(UserError, match="at least"):
        train_options(parse("/train words=10"))
    with pytest.raises(UserError, match="hours"):
        train_options(parse("/train hours=0"))
    with pytest.raises(UserError, match="name"):
        train_options(parse("/train name=../x"))
    with pytest.raises(UserError, match="twice"):
        parse("/train size=tiny size=small")
    with pytest.raises(UserError, match="needs a value"):
        parse("/train size=")


def test_write_keeps_case_of_text():
    cmd = parse("/WRITE Once Upon A Time")
    assert cmd.name == "write" and cmd.text == "Once Upon A Time"
