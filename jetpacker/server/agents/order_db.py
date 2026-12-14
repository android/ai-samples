from __future__ import annotations

import asyncio
import json
import re
from typing import Any, AsyncGenerator

from google.adk.agents.invocation_context import InvocationContext
from google.adk.agents.parallel_agent import ParallelAgent
from google.adk.events.event import Event
from google.genai import types

from agents.base import (
    BOOKING_ASSISTANT_CATALOG_ID,
    SHOPPING_ASSISTANT_CATALOG_ID,
    LIVE_SEAT_PATCH_DELAY_SEC,
    PROGRESSIVE_SKELETON_DELAY_SEC,
    BaseSimulationAgent,
    PaymentMethod,
    _get_genai_client,
    _resolve_airport,
    calculatePrice,
    generate_order_code,
    decrement_units_left,
    random_id,
    sessions,
)
from schemas import (
    FlightConfigProposal,
    FlightOptionSchema,
    ProductOptionSchema,
    PurchaseConfigProposal,
)


def _build_fallback_flight_config() -> dict[str, Any]:
    """Builds a deterministic, route-accurate flight configuration for any trip."""

    category = "Gaming consoles"
    base_fare = 500

    tax_rate = 0.2
    shipping_rate = 50
    payment_methods = [
        PaymentMethod.CREDIT_CARD,
        PaymentMethod.DEBIT_CARD,
        PaymentMethod.PAYPAL,
        PaymentMethod.APPLE_PAY,
        PaymentMethod.GOOGLE_PAY,
    ]
    status_badge = "Searching..."

    options = [
        {
            "id": "opt_1",
            "productName": "Sony PlayStation 5",
            "brand": "Sony",
            "merchant": "Amazon",
            "totalPrice": calculatePrice(
                base_fare + 1000, tax=tax_rate, shipping=shipping_rate
            ),
            "baseFare": base_fare + 1000,
            "shippingCost": shipping_rate,
            "estimatedTax": tax_rate,
            "paymentMethods": payment_methods,
            "imgUrl": "https://encrypted-tbn3.gstatic.com/shopping?q=tbn:ANd9GcRPsCNsc1imiTnCbU-jjLqMeAwfacjzbb8BGYZbtK9gN0b9yp_6lB9G_YZFePRGR8U8yt3khU8DcQTTpJKd1SIcX1WRMgcQhzmzSTkEkQUCXjNZE0sfN25N6dwJmEGyeX7Pwv2MRpilJNk&usqp=CAc",
            "badge": "TOP RATED",
            "color": ["Black", "White", "Cream"],
            "deliveryEstimate": "2-3 days",
            "returnPolicy": "30-day return policy",
            "liveUpdateAlert": "Only 9 left at this price",
            "inStock": True,
        },
        {
            "id": "opt_2",
            "productName": "Microsoft Xbox Series X",
            "brand": "Microsoft",
            "merchant": "Best Buy",
            "totalPrice": calculatePrice(
                base_fare + 55, tax=tax_rate, shipping=shipping_rate
            ),
            "baseFare": base_fare + 55,
            "shippingCost": shipping_rate,
            "estimatedTax": tax_rate,
            "paymentMethods": payment_methods,
            "imgUrl": "https://commons.wikimedia.org/wiki/Special:FilePath/Xbox_Series_X_2.jpg?width=600",
            "badge": "FASTEST DELIVERY",
            "color": ["Black", "White", "Cream"],
            "deliveryEstimate": "5 days",
            "returnPolicy": "Two weeks",
            "liveUpdateAlert": "Only 2 left at this price",
            "inStock": True,
        },
        {
            "id": "opt_3",
            "productName": "Nintendo Switch OLED",
            "brand": "Nintendo",
            "merchant": "GameStop",
            "totalPrice": calculatePrice(
                base_fare, tax=tax_rate, shipping=shipping_rate
            ),
            "baseFare": base_fare,
            "shippingCost": shipping_rate,
            "estimatedTax": tax_rate,
            "paymentMethods": payment_methods,
            "imgUrl": "https://commons.wikimedia.org/wiki/Special:FilePath/Nintendo_Switch_%E2%80%93_OLED-Modell%2C_Konsole_und_Dock_20230506.png?width=600",
            "badge": "BEST VALUE",
            "color": ["Black", "White", "Cream"],
            "deliveryEstimate": "3-4 days",
            "returnPolicy": "30-day return policy",
            "liveUpdateAlert": "Only 2 left at this price",
            "inStock": True,
        },
    ]

    return {
        "category": category,
        "currency": "USD",
        "paymentMethods": payment_methods,
        "paymentMethod": PaymentMethod.CREDIT_CARD,  # Chosen payment method by the client
        "estimatedTax": tax_rate,
        "rationale": (
            "The PlayStation 5 is the top-rated console, the Xbox Series X is"
            " the fastest to arrive, and the Nintendo Switch OLED is the best"
            " value for your budget."
        ),
        "orderCode": generate_order_code(),
        "statusBadge": status_badge,
        "filters": "",
        "options": options,
    }


class SingleItemPurchaseSimulationAgent(BaseSimulationAgent):
    name: str = "single_item_purchase"
    item_title: str = "Item"
    item_data: dict[str, Any] = {}
    full_itinerary: list[dict[str, Any]] = []
    user_request: str = ""

    async def _generate_product_search_config(
        self, fallback: dict[str, Any]
    ) -> dict[str, Any]:
        try:
            client = _get_genai_client()
            prompt = (
                "You are a personal shopping assistant. Find products for the user"
                " and return them as a PurchaseConfigProposal JSON.\n"
                f"User's request: {self.user_request}\n"
                f"Additional product details (may be empty): {json.dumps(self.item_data)}\n"
                "The user's request takes priority over the additional details.\n\n"
                "HARD CONSTRAINTS (every option must satisfy all of these):\n"
                "- Every option's price must be within the budget stated in the request.\n"
                "- Use the currency stated in the request (or the one implied by its"
                " symbol) for all prices, and set `currency` to its ISO code.\n"
                "- Exactly 3 options, each from a different brand, unless the request"
                " names a specific brand.\n"
                "- Every option must match the category, brand and features named in"
                " the request.\n"
                "- For each product fetch only new items. and not used or restroed items.\n"
                "If the constraints can't all be met, say so in `rationale` instead"
                " of breaking them.\n\n"
                "Fields:\n"
                "- `category`: the product category (e.g. 'Gaming consoles').\n"
                "- `currency`: the ISO code of the currency used for all prices.\n"
                "- `rationale`: 1 concise sentence explaining how the recommended"
                " products fit the user's request (never mention 'AI' or 'A2UI').\n"
                "- put the search constraints from the prompt in a single string \n"
                " field called `searchConstraints` example: Black · Refurbished · Under $500 .\n"
                "- `options`: 3 distinct, realistic products, each with a unique"
                " `id`, `productName`, `brand`, `merchant`, `imgUrl`, `baseFare`, `paymentMethods`, "
                " `shippingCost`, `estimatedTax`, `color`, `deliveryEstimate`, "
                " `returnPolicy`, `liveUpdateAlert`, `stockLeft` and a short badge (e.g. 'BEST"
                " VALUE', 'TOP RATED', 'FASTEST DELIVERY' — never mention 'AI' or"
                " 'A2UI'). Set `inStock` to true.\n"
                "- `stockLeft`: the number of units left in stock, only if the"
                " merchant's page or search result states it (e.g. 'Only 3 left');"
                " otherwise 0. Never guess it.\n"
                "- Use Google Search to find each product's `imgUrl`: a direct,"
                " publicly reachable image URL (ending in .jpg, .png or .webp)"
                " taken from a search result. The image is shown as a small"
                " 84x84 dp square thumbnail (center-cropped), so prefer a"
                " lightweight image: roughly 200-600 px on its longest side and"
                " well under 200 KB, showing the product alone and centered on a"
                " plain background. Avoid large originals, banners, lifestyle"
                " shots, and URLs with big-size parameters. Never guess or invent"
                " URLs; use an empty string if no real image URL is found.\n"
                "- Use an empty string, empty list, or 0 for any other field you"
                " don't know (`variant`, `color`, `liveUpdateAlert`,"
                " `estimatedTax`, `baseFare`).\n\n"
                "Before answering, check that every option's price is within the"
                " user's budget."
            )
            response = None
            # Fall back to the next model when one is overloaded (503).
            for model in (
                "gemini-4-hydrogen",
                "gemini-3.6-flash",
                "gemini-3.1-flash-lite",
                "gemini-3.8-flash",
            ):
                try:
                    response = await asyncio.to_thread(
                        client.models.generate_content,
                        model=model,
                        contents=prompt,
                        config=types.GenerateContentConfig(
                            response_mime_type="application/json",
                            response_schema=PurchaseConfigProposal,
                            tools=[types.Tool(google_search=types.GoogleSearch())],
                            temperature=0.3,
                        ),
                    )
                    break
                except Exception as model_err:  # pylint: disable=broad-exception-caught
                    print(f"WARN: Gemini model {model} failed: {model_err}")
                    if model == "gemini-3.8-flash":
                        raise
            if response and response.text:
                parsed = json.loads(response.text)
                if not parsed.get("options"):
                    parsed["options"] = fallback["options"]
                print(
                    f"INFO: Gemini generated a product search config for {self.item_title}:"
                    f" {parsed.get('category')}: ("
                    f"{len(parsed.get('options', []))} options)"
                )
                return parsed
        except Exception as e:  # pylint: disable=broad-exception-caught
            print(
                f"WARN: Gemini product search config fallback used for {self.item_title}: {e}"
            )
        return fallback

    async def _run_async_impl(
        self, ctx: InvocationContext
    ) -> AsyncGenerator[Event, None]:
        session = sessions[ctx.session.id]
        title = self.item_title
        baseline = _build_fallback_flight_config()
        base_first_opt = baseline["options"][0]
        print(f"INFO: Generating a surface for {self.item_title}:")
        # =========================================================================
        # ACT 1: Progressive Streaming & Partial Readiness (FlightConfiguratorShell)
        # =========================================================================
        if session.completed_steps.get(title, 0) < 1:
            initial_data_model = {
                "purchase": {
                    "productId": base_first_opt["id"],
                    "category": baseline["category"],
                    "productName": base_first_opt["productName"],
                    "merchant": base_first_opt["merchant"],
                    "brand": base_first_opt["brand"],
                    "imgUrl": base_first_opt["imgUrl"],
                    "color": base_first_opt["color"],
                    "selectedColor": base_first_opt["color"][0],
                    "productBadge": base_first_opt["badge"],
                    "deliveryEstimate": base_first_opt["deliveryEstimate"],
                    "returnPolicy": base_first_opt["returnPolicy"],
                    "orderCode": baseline["orderCode"],
                    "aiReason": baseline["rationale"],
                    "liveUpdateAlert": base_first_opt["liveUpdateAlert"],
                    "statusBadge": baseline["statusBadge"],
                    "filters": baseline["filters"],
                    "options": baseline["options"],
                    "optionStrings": [],
                },
                "payment": {
                    "paymentMethods": base_first_opt["paymentMethods"],
                    "paymentMethod": baseline["paymentMethod"],
                    "currency": baseline["currency"],
                },
                "price": {
                    "baseFare": base_first_opt["baseFare"],
                    "totalPrice": base_first_opt["totalPrice"],
                    "shippingCost": base_first_opt["shippingCost"],
                    "estimatedTax": baseline["estimatedTax"],
                },
            }

            # 1a. Emit createSurface (sendDataModel=True) + initial data model +
            #     ShoppingConfiguratorShell referencing unresolved child 'product_selector'
            #     so the skeleton shimmer renders while Gemini generates options.
            yield self._create_a2ui_event(
                ctx,
                author=title,
                messages=[
                    {
                        "version": "v0.9",
                        "createSurface": {
                            "surfaceId": title,
                            "catalogId": SHOPPING_ASSISTANT_CATALOG_ID,
                            "sendDataModel": True,
                        },
                    },
                    {
                        "version": "v0.9",
                        "updateDataModel": {
                            "surfaceId": title,
                            "path": "/",
                            "value": initial_data_model,
                        },
                    },
                    {
                        "version": "v0.9",
                        "updateComponents": {
                            "surfaceId": title,
                            "components": [
                                {
                                    "id": "root",
                                    "component": "ShoppingConfiguratorShell",
                                    "category": {"path": "/purchase/category"},
                                    "statusBadge": {"path": "/purchase/statusBadge"},
                                    "filters": {"path": "/purchase/filters"},
                                    "bodySlot": "product_selector",
                                }
                            ],
                        },
                    },
                ],
            )

            # Generate live products options & rationale via Gemini 3.6 Flash while shimmer shows
            config = await self._generate_product_search_config(baseline)
            options = config["options"]
            for index, opt in enumerate(options):
                opt["id"] = opt.get("id") or random_id()
                stock_left = opt.get("stockLeft") or 0
                opt["liveUpdateAlert"] = opt.get("liveUpdateAlert") or (
                    f"Only {stock_left} left in stock"
                    if 0 < stock_left <= 10
                    else f"Only {index + 2} units left in the stock"
                )
                opt["imgUrl"] = (
                    opt.get("imgUrl")
                    or "https://encrypted-tbn0.gstatic.com/images?q=tbn:ANd9GcQ1VUzI7wCcqoStwL8Lx17YS0czVV-9vPSHGRulHUtfxw&s"
                )
                opt["paymentMethods"] = (
                    opt.get("paymentMethods") or baseline["paymentMethods"]
                )
                opt["color"] = (
                    opt.get("color")
                    if (opt.get("color") and len(opt.get("color")) > 0)
                    else ["Black", "White"]
                )

            first_opt = options[0]
            option_strings = [
                f"{opt['id']} | "
                f"{opt['brand']} | {opt['productName']} | {opt.get('merchant')} | "
                f"{calculatePrice(opt['baseFare'], opt['estimatedTax'], opt['shippingCost'])}| "
                f"{opt['baseFare']} | {opt['estimatedTax']} | {opt['shippingCost']} | "
                f"{opt['badge']} | "
                f"{';'.join(opt['color'])} | "
                f"{opt['deliveryEstimate']} | "
                f"{opt['returnPolicy']} | "
                f"{opt['liveUpdateAlert']} | "
                f"{opt['inStock']} | "
                f"{opt['imgUrl']} | "
                for opt in options
            ]
            for i, option_string in enumerate(option_strings):
                print(f"INFO: option_strings[{i}]: {option_string}")

            ai_reason = config.get("rationale") or baseline["rationale"]
            paymentMethod = (
                first_opt.get("paymentMethods")[0] or baseline["paymentMethod"]
            )
            id = first_opt["id"] or "1111"
            currency = config["currency"] or baseline["currency"]
            orderCode = baseline["orderCode"]
            baseFare = first_opt["baseFare"] or 500
            estimatedTax = first_opt["estimatedTax"] or baseline["estimatedTax"]
            shippingCost = first_opt["shippingCost"] or 0
            totalPrice = calculatePrice(baseFare, estimatedTax, shippingCost)
            statusBadge = "Top picks"

            # 1b. Stream the Gemini-generated data model & resolved 'flight_selector'
            yield self._create_a2ui_event(
                ctx,
                author=title,
                messages=[
                    {
                        "version": "v0.9",
                        "updateDataModel": {
                            "surfaceId": title,
                            "path": "/purchase",
                            "value": {
                                "productId": id,
                                "category": config["category"],
                                "productName": first_opt["productName"],
                                "brand": first_opt["brand"],
                                "merchant": first_opt["merchant"],
                                "imgUrl": first_opt["imgUrl"],
                                "color": first_opt["color"],
                                "productBadge": first_opt["badge"],
                                "deliveryEstimate": first_opt["deliveryEstimate"],
                                "returnPolicy": first_opt["returnPolicy"],
                                "orderCode": orderCode,
                                "aiReason": ai_reason,
                                "liveUpdateAlert": first_opt["liveUpdateAlert"],
                                "statusBadge": statusBadge,
                                "filters": config.get("searchConstraints")
                                or baseline["filters"],
                                "options": options,
                                "optionStrings": option_strings,
                            },
                        },
                    },
                    {
                        "version": "v0.9",
                        "updateDataModel": {
                            "surfaceId": title,
                            "path": "/payment",
                            "value": {
                                "paymentMethods": first_opt["paymentMethods"],
                                "paymentMethod": paymentMethod,
                                "currency": currency,
                            },
                        },
                    },
                    {
                        "version": "v0.9",
                        "updateDataModel": {
                            "surfaceId": title,
                            "path": "/price",
                            "value": {
                                "baseFare": baseFare,
                                "totalPrice": totalPrice,
                                "shippingCost": shippingCost,
                                "estimatedTax": estimatedTax,
                            },
                        },
                    },
                    {
                        "version": "v0.9",
                        "updateComponents": {
                            "surfaceId": title,
                            "components": [
                                {
                                    "id": "product_selector",
                                    "component": "ShoppingOptionsSelector",
                                    "aiReason": {"path": "/purchase/aiReason"},
                                    "options": {"path": "/purchase/optionStrings"},
                                    "productId": {"path": "/purchase/productId"},
                                    "productName": {"path": "/purchase/productName"},
                                    "totalPrice": {"path": "/price/totalPrice"},
                                    "arrivalTime": {
                                        "path": "/purchase/deliveryEstimate"
                                    },
                                    "brand": {"path": "/purchase/brand"},
                                    "merchant": {"path": "/purchase/merchant"},
                                    "imgUrl": {"path": "/purchase/imgUrl"},
                                    "color": {"path": "/purchase/color"},
                                    "badge": {"path": "/purchase/productBadge"},
                                    "returnPolicy": {"path": "/purchase/returnPolicy"},
                                    "confirmBtnText": "Select & Continue to Checkout",
                                    "action": {
                                        "event": {
                                            "name": "select_product",
                                            "context": {
                                                "agentId": title,
                                                "selectionType": "select_product",
                                            },
                                        }
                                    },
                                }
                            ],
                        },
                    },
                ],
            )

            if title not in session.pause_events:
                session.pause_events[title] = asyncio.Event()
            else:
                session.pause_events[title].clear()

            await session.pause_events[title].wait()
            session.completed_steps[title] = 1
        else:
            config = await self._generate_product_search_config(baseline)
            options = config["options"]
            first_opt = options[0]

        # # Resolve which product option the user picked in Act 1
        act1_resp = session.results.get(title)
        chosen_opt = first_opt
        totalPrice = None
        color = None
        if isinstance(act1_resp, dict):
            productId = act1_resp.get("productId") or None
            productName = act1_resp.get("productName") or None
            totalPrice = act1_resp.get("totalPrice") or None
            arrivalTime = act1_resp.get("arrivalTime") or None
            brand = act1_resp.get("brand") or None
            merchant = act1_resp.get("merchant") or None
            imgUrl = act1_resp.get("imgUrl") or None
            badge = act1_resp.get("productBadge") or None
            selectedColor = act1_resp.get("selectedColor") or None
            returnPolicy = act1_resp.get("returnPolicy") or None
            for opt in options:
                if productId and opt["id"] == productId:
                    chosen_opt = opt
                    color = chosen_opt.get("color") or None
                    print(f"INFO: chosen_opt color: {color}")
                    break
        else:
            raise ValueError("Unexpected response format for Act 1")

        # =========================================================================
        # ACT 2: Hybrid Catalogs + Custom Compose Canvas Fuselage + Reactive Binding
        # =========================================================================
        if session.completed_steps.get(title, 0) < 2:
            # 2a. First update FlightConfiguratorShell to point to unresolved
            #     'place_order' so multi-slot shimmer renders
            yield self._create_a2ui_event(
                ctx,
                author=title,
                messages=[
                    {
                        "version": "v0.9",
                        "updateDataModel": {
                            "surfaceId": title,
                            "path": "/purchase/productId",
                            "value": productId,
                        },
                    },
                    {
                        "version": "v0.9",
                        "updateDataModel": {
                            "surfaceId": title,
                            "path": "/purchase/productName",
                            "value": productName,
                        },
                    },
                    {
                        "version": "v0.9",
                        "updateDataModel": {
                            "surfaceId": title,
                            "path": "/purchase/totalPrice",
                            "value": totalPrice,
                        },
                    },
                    {
                        "version": "v0.9",
                        "updateDataModel": {
                            "surfaceId": title,
                            "path": "/purchase/arrivalTime",
                            "value": arrivalTime,
                        },
                    },
                    {
                        "version": "v0.9",
                        "updateDataModel": {
                            "surfaceId": title,
                            "path": "/purchase/brand",
                            "value": brand,
                        },
                    },
                    {
                        "version": "v0.9",
                        "updateDataModel": {
                            "surfaceId": title,
                            "path": "/purchase/merchant",
                            "value": merchant,
                        },
                    },
                    {
                        "version": "v0.9",
                        "updateDataModel": {
                            "surfaceId": title,
                            "path": "/purchase/imgUrl",
                            "value": imgUrl,
                        },
                    },
                    {
                        "version": "v0.9",
                        "updateDataModel": {
                            "surfaceId": title,
                            "path": "/purchase/color",
                            "value": color,
                        },
                    },
                    {
                        "version": "v0.9",
                        "updateDataModel": {
                            "surfaceId": title,
                            "path": "/purchase/productBadge",
                            "value": badge,
                        },
                    },
                    {
                        "version": "v0.9",
                        "updateDataModel": {
                            "surfaceId": title,
                            "path": "/purchase/statusBadge",
                            "value": "Checkout",
                        },
                    },
                    {
                        "version": "v0.9",
                        "updateDataModel": {
                            "surfaceId": title,
                            "path": "/purchase/selectedColor",
                            "value": selectedColor,
                        },
                    },
                    {
                        "version": "v0.9",
                        "updateDataModel": {
                            "surfaceId": title,
                            "path": "/purchase/returnPolicy",
                            "value": returnPolicy,
                        },
                    },
                    {
                        "version": "v0.9",
                        "updateDataModel": {
                            "surfaceId": title,
                            "path": "/purchase/liveUpdateAlert",
                            "value": chosen_opt["liveUpdateAlert"],
                        },
                    },
                    {
                        "version": "v0.9",
                        "updateDataModel": {
                            "surfaceId": title,
                            "path": "/payment/paymentMethods",
                            "value": chosen_opt["paymentMethods"],
                        },
                    },
                    {
                        "version": "v0.9",
                        "updateDataModel": {
                            "surfaceId": title,
                            "path": "/price",
                            "value": {
                                "baseFare": chosen_opt["baseFare"] or None,
                                "totalPrice": totalPrice or None,
                                "shippingCost": chosen_opt["shippingCost"] or None,
                                "estimatedTax": chosen_opt["estimatedTax"] or None,
                            },
                        },
                    },
                    {
                        "version": "v0.9",
                        "updateComponents": {
                            "surfaceId": title,
                            "components": [
                                {
                                    "id": "root",
                                    "component": "ShoppingConfiguratorShell",
                                    "category": {"path": "/purchase/category"},
                                    "statusBadge": {"path": "/purchase/statusBadge"},
                                    "filters": {"path": "/purchase/filters"},
                                    "bodySlot": "place_order",
                                }
                            ],
                        },
                    },
                ],
            )

            await asyncio.sleep(PROGRESSIVE_SKELETON_DELAY_SEC * 0.75)

            # 2b. Stream the Hybrid Catalog components:
            #     - Standard M3 Column ('place_order')
            #     - Custom 'SelectedOption' wrapping the bound selected option
            #     - Custom 'SelectColor' for selecting the product color
            #     - Custom 'SelectPaymentMethod' for selecting a payment method
            yield self._create_a2ui_event(
                ctx,
                author=title,
                messages=[
                    {
                        "version": "v0.9",
                        "updateDataModel": {
                            "surfaceId": title,
                            "path": "/flight/statusBadge",
                            "value": "CABIN READY",
                        },
                    },
                    {
                        "version": "v0.9",
                        "updateComponents": {
                            "surfaceId": title,
                            "components": [
                                {
                                    "id": "place_order",
                                    "component": "Column",
                                    "children": [
                                        "selected_option",
                                        "selected_product_selections",
                                    ],
                                },
                                {
                                    "id": "selected_option",
                                    "component": "SelectedShoppingOption",
                                    "aiReason": {"path": "/purchase/aiReason"},
                                    "productId": {"path": "/purchase/productId"},
                                    "productName": {"path": "/purchase/productName"},
                                    "totalPrice": {"path": "/price/totalPrice"},
                                    "arrivalTime": {
                                        "path": "/purchase/deliveryEstimate"
                                    },
                                    "brand": {"path": "/purchase/brand"},
                                    "merchant": {"path": "/purchase/merchant"},
                                    "imgUrl": {"path": "/purchase/imgUrl"},
                                    "badge": {"path": "/purchase/productBadge"},
                                    "liveUpdateAlert": {
                                        "path": "/purchase/liveUpdateAlert"
                                    },
                                    "returnPolicy": {"path": "/purchase/returnPolicy"},
                                },
                                {
                                    "id": "selected_product_selections",
                                    "component": "SelectedProductSelections",
                                    "title": "PRODUCT COLOR SELECTION",
                                    "color": ";".join(color or []),
                                    "paymentMethods": {
                                        "path": "/payment/paymentMethods"
                                    },
                                    "confirmBtnText": "Place Order",
                                    "action": {
                                        "event": {
                                            "name": "confirm_order_config",
                                            "context": {
                                                "agentId": title,
                                                "selectionType": (
                                                    "confirm_order_config"
                                                ),
                                            },
                                        }
                                    },
                                },
                            ],
                        },
                    },
                ],
            )

            # =======================================================================
            # ACT 3: Live Surgical Server Data Patch (mid-selection updateDataModel)
            # =======================================================================
            session.pause_events[title].clear()
            try:
                await asyncio.wait_for(
                    session.pause_events[title].wait(),
                    timeout=LIVE_SEAT_PATCH_DELAY_SEC,
                )
            except asyncio.TimeoutError:
                chosen_opt["liveUpdateAlert"] = decrement_units_left(
                    chosen_opt.get("liveUpdateAlert") or ""
                )
                yield self._create_a2ui_event(
                    ctx,
                    author=title,
                    messages=[
                        {
                            "version": "v0.9",
                            "updateDataModel": {
                                "surfaceId": title,
                                "path": "/purchase/liveUpdateAlert",
                                "value": chosen_opt["liveUpdateAlert"],
                            },
                        },
                    ],
                )
                await session.pause_events[title].wait()

            # =======================================================================
            # ACT 4: Synchronized clientDataModel & Itinerary & Confirmation
            # =======================================================================
            act3_resp = session.results.get(title)
            paymentMethod = PaymentMethod.CREDIT_CARD
            selected_color = "white"

            if isinstance(act3_resp, dict):
                paymentMethod = act3_resp.get("paymentMethod", paymentMethod)
                selected_color = act3_resp.get("selectedColor", selected_color)

            yield self._create_a2ui_event(
                ctx,
                author=title,
                messages=[
                    {
                        "version": "v0.9",
                        "updateDataModel": {
                            "surfaceId": title,
                            "path": "/payment/paymentMethod",
                            "value": paymentMethod,
                        },
                    },
                    {
                        "version": "v0.9",
                        "updateDataModel": {
                            "surfaceId": title,
                            "path": "/purchase/selectedColor",
                            "value": selected_color,
                        },
                    },
                    {
                        "version": "v0.9",
                        "updateDataModel": {
                            "surfaceId": title,
                            "path": "/purchase/orderCode",
                            "value": generate_order_code(),
                        },
                    },
                    {
                        "version": "v0.9",
                        "updateDataModel": {
                            "surfaceId": title,
                            "path": "/purchase/statusBadge",
                            "value": "Order placed",
                        },
                    },
                    {
                        "version": "v0.9",
                        "updateComponents": {
                            "surfaceId": title,
                            "components": [
                                {
                                    "id": "root",
                                    "component": "OrderConfirmation",
                                    "orderCode": {"path": "/purchase/orderCode"},
                                    "productId": {"path": "/purchase/productId"},
                                    "productName": {"path": "/purchase/productName"},
                                    "arrivalTime": {
                                        "path": "/purchase/deliveryEstimate"
                                    },
                                    "brand": {"path": "/purchase/brand"},
                                    "merchant": {"path": "/purchase/merchant"},
                                    "imgUrl": {"path": "/purchase/imgUrl"},
                                    "paymentMethod": {"path": "/payment/paymentMethod"},
                                    "selectedColor": {
                                        "path": "/purchase/selectedColor"
                                    },
                                    "totalPrice": {"path": "/price/totalPrice"},
                                    "returnPolicy": {"path": "/purchase/returnPolicy"},
                                }
                            ],
                        },
                    },
                ],
            )

            yield self._create_end_event(ctx, author=title)
            await asyncio.sleep(0.5)
            session.completed_steps[title] = 2
