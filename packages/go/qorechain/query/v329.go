package query

import (
	"encoding/json"
	"net/url"
	"strconv"
)

// REST reads added for chain v3.2.9. Bodies are returned raw, like the other
// module reads of RestClient.

// REST routes read here.
const (
	XqoreTotalsPath     = "/qorechain/xqore/v1/totals"
	XqoreParamsPath     = "/qorechain/xqore/v1/params"
	FairblockConfigPath = "/qorechain/fairblock/v1/config"
	QCBParamsPath       = "/qorechain/bridge/v1/qcb/params"
	QCBRoutesPath       = "/qorechain/bridge/v1/qcb/routes"
)

func pageQuery(pageKey string, limit uint64) map[string]string {
	q := map[string]string{}
	if pageKey != "" {
		q["pagination.key"] = pageKey
	}
	if limit > 0 {
		q["pagination.limit"] = strconv.FormatUint(limit, 10)
	}
	return q
}

// GetXqoreTotals returns the xQORE totals: total locked and xQORE supply.
func (c *RestClient) GetXqoreTotals() (json.RawMessage, error) {
	return c.Get(XqoreTotalsPath, nil)
}

// GetXqoreParams returns the xQORE module parameters.
func (c *RestClient) GetXqoreParams() (json.RawMessage, error) {
	return c.Get(XqoreParamsPath, nil)
}

// GetQCAPool returns a validator's QCA pool classification
// (/qorechain/qca/v1/pool/{validator}).
func (c *RestClient) GetQCAPool(validatorAddress string) (json.RawMessage, error) {
	return c.Get("/qorechain/qca/v1/pool/"+url.PathEscape(validatorAddress), nil)
}

// GetSuggestedRollupProfile returns a suggested rollup profile for a use case
// (/qorechain/rdk/v1/suggest_profile/{use_case}).
func (c *RestClient) GetSuggestedRollupProfile(useCase string) (json.RawMessage, error) {
	return c.Get("/qorechain/rdk/v1/suggest_profile/"+url.PathEscape(useCase), nil)
}

// GetBabylonPositions returns one page of an address's Babylon staking
// positions, at most 100 per page (/qorechain/babylon/v1/positions/{address}).
// pageKey is the previous page's pagination.next_key as the node returned it
// (empty for the first page); limit 0 lets the node choose.
func (c *RestClient) GetBabylonPositions(address, pageKey string, limit uint64) (json.RawMessage, error) {
	return c.Get("/qorechain/babylon/v1/positions/"+url.PathEscape(address), pageQuery(pageKey, limit))
}

// GetFairblockConfig returns the fair-ordering configuration.
func (c *RestClient) GetFairblockConfig() (json.RawMessage, error) {
	return c.Get(FairblockConfigPath, nil)
}

// --- QCB bridge (chain v3.2.9) ---

// GetQCBParams returns the QCB parameters.
func (c *RestClient) GetQCBParams() (json.RawMessage, error) {
	return c.Get(QCBParamsPath, nil)
}

// GetQCBRoutes returns the QCB routes and their state.
func (c *RestClient) GetQCBRoutes() (json.RawMessage, error) {
	return c.Get(QCBRoutesPath, nil)
}

// GetQCBAssets returns the assets of one QCB route.
func (c *RestClient) GetQCBAssets(route string) (json.RawMessage, error) {
	return c.Get("/qorechain/bridge/v1/qcb/assets/"+url.PathEscape(route), nil)
}

// GetQCBDeposit returns one QCB deposit by id.
func (c *RestClient) GetQCBDeposit(id string) (json.RawMessage, error) {
	return c.Get("/qorechain/bridge/v1/qcb/deposit/"+url.PathEscape(id), nil)
}

// GetQCBWithdrawal returns one QCB withdrawal by id.
func (c *RestClient) GetQCBWithdrawal(id string) (json.RawMessage, error) {
	return c.Get("/qorechain/bridge/v1/qcb/withdrawal/"+url.PathEscape(id), nil)
}

// GetQCBWithdrawals returns one page of the withdrawals of a QCB route.
// pageKey and limit work as in GetBabylonPositions.
func (c *RestClient) GetQCBWithdrawals(route, pageKey string, limit uint64) (json.RawMessage, error) {
	return c.Get("/qorechain/bridge/v1/qcb/withdrawals/"+url.PathEscape(route), pageQuery(pageKey, limit))
}
