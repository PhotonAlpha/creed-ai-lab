/** "Load example": an OpenAPI 3.0 document that exercises every conversion rule the page applies. */
export const EXAMPLE_OPENAPI = `openapi: 3.0.3
info:
  title: Shop API
  version: '1.0'
paths:
  /orders:
    post:
      operationId: createOrder
      summary: Create an order
      requestBody:
        $ref: '#/components/requestBodies/OrderBody'
      responses:
        '201':
          description: Created
          content:
            application/json:
              schema:
                $ref: '#/components/schemas/Order'
        '400':
          $ref: '#/components/responses/Problem'
  /orders/{id}:
    get:
      operationId: getOrder
      parameters:
        - { name: id, in: path, required: true, schema: { type: string } }
      responses:
        '200':
          description: The order
          content:
            application/json:
              schema:
                $ref: '#/components/schemas/Order'
components:
  requestBodies:
    OrderBody:
      required: true
      content:
        application/json:
          schema:
            $ref: '#/components/schemas/Order'
  responses:
    Problem:
      description: Bad request
      content:
        application/problem+json:
          schema:
            type: object
            required: [title]
            properties:
              title: { type: string }
              detail: { type: string }
  schemas:
    Order:
      type: object
      required: [id, customerEmail, items]
      properties:
        id:
          type: string
          readOnly: true          # in a response only
          example: ord-1001
        customerEmail:
          type: string
          format: email
          example: alice@example.com
        couponCode:
          type: string
          writeOnly: true         # in a request only
        note:
          type: string
          nullable: true          # 3.0 nullable -> type: [string, "null"]
        status:
          type: string
          enum: [NEW, PAID, SHIPPED]
          default: NEW
        createdAt:
          type: string
          format: date-time
          readOnly: true
        items:
          type: array
          minItems: 1
          items:
            $ref: '#/components/schemas/OrderItem'
    OrderItem:
      type: object
      required: [sku, quantity]
      properties:
        sku: { type: string, pattern: '^[A-Z]{3}-\\d{4}$', example: ABC-1234 }
        quantity: { type: integer, format: int32, minimum: 0, exclusiveMinimum: true }
        price: { type: number, format: double, minimum: 0 }
`;
