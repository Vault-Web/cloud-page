# Cloud Page

Cloud Page is the backend service for file and folder management in the Vault Web ecosystem. It provides APIs for browsing, creating, updating, deleting, searching, sharing, and downloading files securely.

The [file browser and editor](https://github.com/Vault-Web/vault-web/tree/main/frontend/src/app/pages/cloud)
live in the Vault Web portal. Vault Web handles sign-in. Cloud Page stores file
metadata in its own PostgreSQL database and reads user files from disk.

## Quick Start

- [Start the backend locally](backend/README.md#local-development) with the Vault Web development database.
- [Run the tests](backend/README.md#running-tests) with Java 21 and the Maven wrapper.
- [Deploy the stack](https://github.com/Vault-Web/deploy#1-deploy-stack) and [assign storage to each account](https://github.com/Vault-Web/deploy#8-cloud-page-user-root-folder-mapping).

## Features

| Task | Guide |
| --- | --- |
| Browse and retrieve files | [Search](backend/README.md#search), [inline viewing](backend/README.md#inline-file-viewing) and [folder downloads](backend/README.md#folder-archive-download) |
| Upload and manage storage | [Duplicate-content hints](backend/README.md#duplicate-content-hints) and [storage quotas](backend/README.md#storage-quota-concurrency) |
| Share files and folders | [Secure Send links](backend/README.md#secure-send) and [sharing between users](backend/README.md#user-to-user-sharing) |
| Scan a folder on demand | [Optional ClamAV setup](backend/README.md#clamav) |

## Project Structure

See the [source directory](DIRECTORY.md#backend) and the [versioned OpenAPI contract](backend/README.md#versioned-openapi-contract).

## Questions

[Open an issue](https://github.com/Vault-Web/cloud-page/issues) for backend problems.
For portal setup, see [Vault Web local development](https://github.com/Vault-Web/vault-web#local-development).
