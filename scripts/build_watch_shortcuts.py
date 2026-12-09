#!/usr/bin/env python3
"""Build ModelFlow's Watch shortcuts without putting a real access token in them."""

import argparse
import plistlib
import subprocess
import tempfile
from pathlib import Path
from uuid import uuid4


def action(identifier, **parameters):
    return {
        "WFWorkflowActionIdentifier": f"is.workflow.actions.{identifier}",
        "WFWorkflowActionParameters": parameters,
    }


def output_action(identifier, name, **parameters):
    identifier_uuid = str(uuid4()).upper()
    reference = {"Type": "ActionOutput", "OutputUUID": identifier_uuid, "OutputName": name}
    return action(identifier, UUID=identifier_uuid, **parameters), reference


def text(*parts):
    value = ""
    attachments = {}
    for part in parts:
        if isinstance(part, str):
            value += part
        else:
            offset = len(value.encode("utf-16-le")) // 2
            attachments[f"{{{offset}, 1}}"] = part
            value += "\ufffc"
    return {
        "WFSerializationType": "WFTextTokenString",
        "Value": {"string": value, "attachmentsByRange": attachments},
    }


def attachment(reference):
    return {"WFSerializationType": "WFTextTokenAttachment", "Value": reference}


def dictionary(**items):
    return {
        "WFSerializationType": "WFDictionaryFieldValue",
        "Value": {"WFDictionaryFieldValueItems": [
            {"WFItemType": 0, "WFKey": text(key), "WFValue": value}
            for key, value in items.items()
        ]},
    }


def request(url, token, message=None):
    params = {
        "WFURL": url,
        "WFHTTPHeaders": dictionary(Authorization=text("Bearer ", token)),
        "WFHTTPMethod": "POST" if message else "GET",
    }
    if message:
        params["WFHTTPBodyType"] = "JSON"
        params["WFJSONValues"] = dictionary(message=text(message))
    return output_action("downloadurl", "Contents of URL", **params)


def value(key, source):
    return output_action(
        "getvalueforkey", "Dictionary Value", WFInput=attachment(source),
        WFGetDictionaryValueType="Value", WFDictionaryKey=key,
    )


def new_or_continue(continue_chat):
    server_action, server = output_action("gettext", "Text", WFTextActionText="https://REPLACE-WITH-YOUR-MAC")
    token_action, token = output_action("gettext", "Text", WFTextActionText="REPLACE_WITH_MODELFLOW_REMOTE_TOKEN")
    actions = [server_action, token_action]
    if continue_chat:
        latest_action, latest = request(text(server, "/api/sessions/latest"), token)
        id_action, chat_id = value("id", latest)
        title_action, title = value("title", latest)
        actions.extend([latest_action, id_action, title_action])
        group = str(uuid4()).upper()
        actions.append(action(
            "conditional", GroupingIdentifier=group, WFControlFlowMode=0,
            WFCondition=100, WFInput={"Type": "Variable", "Variable": attachment(chat_id)},
        ))
        url = text(server, "/api/sessions/", chat_id, "/messages")
        prompt = text("Continue ", title)
    else:
        url = text(server, "/api/sessions/with-message")
        prompt = "What would you like to ask ModelFlow?"

    ask_action, message = output_action("ask", "Provided Input", WFInputType="Text", WFAskActionPrompt=prompt)
    post_action, response = request(url, token, message)
    receipt_action, receipt = value("receipt", response)
    actions.extend([ask_action, post_action, receipt_action, action("showresult", Text=text(receipt))])
    if continue_chat:
        actions.extend([
            action("conditional", GroupingIdentifier=group, WFControlFlowMode=1),
            action("showresult", Text="No chats yet. Run New ModelFlow Chat first."),
            action("conditional", GroupingIdentifier=group, WFControlFlowMode=2),
        ])
    return {
        "WFWorkflowActions": actions,
        "WFWorkflowClientVersion": "4018.0.4",
        "WFWorkflowMinimumClientVersion": 900,
        "WFWorkflowMinimumClientVersionString": "900",
        "WFWorkflowIcon": {"WFWorkflowIconStartColor": 431817727, "WFWorkflowIconGlyphNumber": 61440},
        "WFWorkflowImportQuestions": [],
        "WFWorkflowTypes": ["WatchKit"],
        "WFQuickActionSurfaces": [],
        "WFWorkflowInputContentItemClasses": [],
        "WFWorkflowOutputContentItemClasses": [],
        "WFWorkflowHasShortcutInputVariables": False,
        "WFWorkflowHasOutputFallback": False,
    }


def main():
    args = argparse.ArgumentParser(description=__doc__)
    args.add_argument("directory", type=Path, help="Directory for the generated shortcut files")
    args.add_argument("--sign", action="store_true", help="Sign the placeholder files using macOS Shortcuts")
    options = args.parse_args()
    options.directory.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory() as temporary:
        for name, continue_chat in (("New ModelFlow Chat", False), ("Continue ModelFlow Chat", True)):
            filename = f"{name}.shortcut"
            destination = options.directory / filename
            source = Path(temporary) / filename if options.sign else destination
            source.write_bytes(plistlib.dumps(new_or_continue(continue_chat), fmt=plistlib.FMT_BINARY))
            if options.sign:
                subprocess.run(
                    ["shortcuts", "sign", "--mode", "anyone", "--input", str(source), "--output", str(destination)],
                    check=True,
                )
            print(destination)


if __name__ == "__main__":
    main()
