<!--
SPDX-FileCopyrightText: NOI Techpark <digital@noi.bz.it>

SPDX-License-Identifier: CC0-1.0
-->
# Writer API Authorization
Users accessing the API are authorized via Keycloak / Oauth

## Role based
The legacy way of authorizing access to the API is via roles.  
Users that wish to access the API need to have an `ADMIN` role on the writer client (in production `odh-mobility-writer`), and have that role mapped.  
Users that have the admin role can freely access all endpoints
